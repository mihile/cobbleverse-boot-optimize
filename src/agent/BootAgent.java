package bootagent;

import org.objectweb.asm.*;

import java.io.*;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.net.*;
import java.nio.file.*;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class BootAgent {
    private static final long START_NANOS = System.nanoTime();
    private static final List<String> ALWAYS_BLOCKED_HOSTS = Arrays.asList(
        "chocolateminecraft.com",
        "patreon.com",
        "optifine.net"
    );
    private static final List<String> STARTUP_BLOCKED_HOSTS = Arrays.asList(
        "billing.apexminecrafthosting.com",
        "vsbmeza3.com",
        "bugs.mojang.com",
        "api.cfwidget.com",
        "api.modrinth.com"
    );
    private static final List<String> ALLOWED_HOST_SUBSTRINGS = Arrays.asList(
        "mojang.com",
        "minecraftservices.com",
        "minecraft.net",
        "xboxlive.com",
        "live.com",
        "microsoft.com"
    );

    private static byte[] bootHooksBytes;
    private static volatile boolean hooksDefinedInKnot = false;

    public static final URL FALLBACK_URL;
    static {
        URL u = null;
        try { u = new URI("file:///__bootagent_fallback__").toURL(); } catch (Exception ignored) {}
        FALLBACK_URL = u;
    }

    private static final class EntryLoc {
        final ZipFile zip;
        final String jarUrlPrefix; // "jar:file:/.../mod.jar!/"
        final String zipEntryName; // actual entry name inside zip (handles META-INF/versions/N/...)
        volatile byte[] cachedBytes;
        EntryLoc(ZipFile zip, String jarUrlPrefix, String zipEntryName) {
            this.zip = zip;
            this.jarUrlPrefix = jarUrlPrefix;
            this.zipEntryName = zipEntryName;
        }
    }

    private static final ConcurrentHashMap<Path, Map<String, EntryLoc>> preScannedJars = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, ConcurrentHashMap<String, EntryLoc>> loaderIndices = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, Boolean> loaderHasUnindexed = new ConcurrentHashMap<>();
    private static volatile ConcurrentHashMap<String, EntryLoc> primaryIndex = null;
    private static volatile boolean cacheActive = true;

    private static final AtomicInteger statHits = new AtomicInteger();
    private static final AtomicInteger statMisses = new AtomicInteger();
    private static final AtomicInteger statFallbacks = new AtomicInteger();
    private static final AtomicInteger statByteHits = new AtomicInteger();
    private static final AtomicInteger statByteCacheHits = new AtomicInteger();
    private static final AtomicInteger statMixinHits = new AtomicInteger();
    private static final AtomicInteger statMixinNoOpHits = new AtomicInteger();
    private static final AtomicInteger statMixinMisses = new AtomicInteger();

    // Persistent Post-Mixin Bytecode Cache (BMX4: excludes @ModifyArgs Args$, MixinExtras LocalRefImpl/bridge, and Sponge Mixin $md$ random-hex accessors/invokers)
    private static final int MIXIN_CACHE_MAGIC = 0x424D5834; // "BMX4"
    private static volatile long mixinCacheFingerprint = 0L;
    private static volatile boolean mixinCacheLoaded = false;
    private static volatile boolean mixinCacheSaved = false;
    private static volatile boolean mixinSelected = false;
    private static volatile CompletableFuture<Void> mixinCacheLoadFuture = null;
    private static final ConcurrentHashMap<String, byte[]> mixinByteCache = new ConcurrentHashMap<>(16384);
    private static final Set<String> mixinNoOpCache = ConcurrentHashMap.newKeySet(24576);
    private static volatile List<String> mixinLoadOrder = Collections.emptyList();
    private static final ConcurrentHashMap<String, byte[]> recordedModified = new ConcurrentHashMap<>(16384);
    private static final Set<String> recordedNoOp = ConcurrentHashMap.newKeySet(24576);
    private static final ConcurrentLinkedQueue<String> recordedOrder = new ConcurrentLinkedQueue<>();
    private static volatile java.lang.reflect.Method mixinTransformMethod = null;
    private static volatile ClassLoader knotLoaderRef = null;
    private static volatile boolean predefineStarted = false;

    public static void premain(String agentArgs, Instrumentation inst) {
        log("BootAgent v35 (BMX4 pure performance optimizer) premain started");
        loadBootHooksBytes();
        startLoadMixinCacheAsync();
        installStartupNetworkGuard();
        installBytecodePatches(inst);
        startParallelJarPrescan();
        scheduleCacheCleanup();
        if (agentArgs != null && agentArgs.contains("profile")) {
            startRenderThreadSampler();
        }
    }

    private static long computeMixinFingerprint() {
        long h = 1469598103934665603L;
        try {
            List<Path> files = new ArrayList<>(200);
            Path modsDir = Paths.get("mods");
            if (Files.isDirectory(modsDir)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(modsDir, "*.jar")) {
                    for (Path p : ds) files.add(p);
                }
            }
            Path mf = Paths.get("config", "modernfix-mixins.properties");
            if (Files.isRegularFile(mf)) files.add(mf);
            Path bj = Paths.get("config", "boot.jar");
            if (Files.isRegularFile(bj)) files.add(bj);
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path p : files) {
                String n = p.getFileName().toString();
                for (int i = 0; i < n.length(); i++) { h ^= n.charAt(i); h *= 1099511628211L; }
                if (n.equals("modernfix-mixins.properties")) {
                    for (byte b : Files.readAllBytes(p)) { h ^= (b & 0xFFL); h *= 1099511628211L; }
                } else {
                    long sz = Files.size(p);
                    long mt = Files.getLastModifiedTime(p).toMillis();
                    h ^= sz; h *= 1099511628211L;
                    h ^= mt; h *= 1099511628211L;
                }
            }
        } catch (Throwable ignored) {}
        return h;
    }

    private static void startLoadMixinCacheAsync() {
        mixinCacheLoadFuture = CompletableFuture.runAsync(() -> {
            long t0 = System.nanoTime();
            mixinCacheFingerprint = computeMixinFingerprint();
            Path cacheFile = Paths.get("config", "boot_mixin_cache.bin");
            if (!Files.isRegularFile(cacheFile)) return;
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(cacheFile), 524288))) {
                int magic = in.readInt();
                long fp = in.readLong();
                if (magic != MIXIN_CACHE_MAGIC || fp != mixinCacheFingerprint) {
                    log("Mixin cache invalidated (mods/config changed), will rebuild");
                    return;
                }
                int modCount = in.readInt();
                for (int i = 0; i < modCount; i++) {
                    String name = in.readUTF();
                    int len = in.readInt();
                    byte[] b = new byte[len];
                    in.readFully(b);
                    mixinByteCache.put(name, b);
                }
                int noopCount = in.readInt();
                for (int i = 0; i < noopCount; i++) {
                    mixinNoOpCache.add(in.readUTF());
                }
                int orderCount = in.readInt();
                List<String> order = new ArrayList<>(orderCount);
                for (int i = 0; i < orderCount; i++) {
                    order.add(in.readUTF());
                }
                mixinLoadOrder = order;
                mixinCacheLoaded = true;
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                log("Async loaded safe Mixin cache in " + ms + "ms (modified=" + modCount + ", noop=" + noopCount + ", order=" + orderCount + ")");
            } catch (Throwable t) {
                mixinByteCache.clear();
                mixinNoOpCache.clear();
                mixinLoadOrder = Collections.emptyList();
                mixinCacheLoaded = false;
                log("Failed to load Mixin cache: " + t);
            }
        });
    }

    private static volatile long lastMixinMissNanos = 0L;
    private static final java.util.concurrent.atomic.AtomicBoolean incrementalSaveScheduled = new java.util.concurrent.atomic.AtomicBoolean(false);

    public static void saveMixinCacheNow() {
        if (mixinCacheLoaded || mixinCacheSaved) return;
        synchronized (BootAgent.class) {
            if (mixinCacheLoaded || mixinCacheSaved) return;
            mixinCacheSaved = true;
        }
        writeMergedMixinCache("Saved safe Mixin cache");
    }

    private static void scheduleIncrementalMixinSave() {
        lastMixinMissNanos = System.nanoTime();
        if (recordedModified.size() + recordedNoOp.size() < 150) return;
        if (incrementalSaveScheduled.compareAndSet(false, true)) {
            Thread t = new Thread(() -> {
                try {
                    while (System.nanoTime() - lastMixinMissNanos < 1_500_000_000L) {
                        Thread.sleep(300L);
                    }
                    writeMergedMixinCache("Updated safe Mixin cache (+world-join classes)");
                } catch (InterruptedException ignored) {
                } finally {
                    incrementalSaveScheduled.set(false);
                }
            }, "BootAgent-MixinIncSave");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void writeMergedMixinCache(String label) {
        long t0 = System.nanoTime();
        Path cacheFile = Paths.get("config", "boot_mixin_cache.bin");
        Path tmpFile = Paths.get("config", "boot_mixin_cache.bin.tmp");
        try {
            Files.createDirectories(cacheFile.getParent());
            Map<String, byte[]> mods = new HashMap<>(mixinByteCache);
            mods.putAll(recordedModified);
            Set<String> noops = new HashSet<>(mixinNoOpCache);
            noops.addAll(recordedNoOp);
            // Keep mixinLoadOrder strictly boot-only (so boot time stays <=20s), while caching world-join bytecode!
            LinkedHashSet<String> orderSet = mixinCacheLoaded
                ? new LinkedHashSet<>(mixinLoadOrder)
                : new LinkedHashSet<>(recordedOrder);
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmpFile), 524288))) {
                out.writeInt(MIXIN_CACHE_MAGIC);
                out.writeLong(mixinCacheFingerprint);
                out.writeInt(mods.size());
                for (Map.Entry<String, byte[]> e : mods.entrySet()) {
                    out.writeUTF(e.getKey());
                    byte[] b = e.getValue();
                    out.writeInt(b.length);
                    out.write(b);
                }
                out.writeInt(noops.size());
                for (String s : noops) {
                    out.writeUTF(s);
                }
                out.writeInt(orderSet.size());
                for (String s : orderSet) {
                    out.writeUTF(s);
                }
            }
            Files.move(tmpFile, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            // Fold into live caches so we don't re-save the same classes
            mixinByteCache.putAll(recordedModified);
            mixinNoOpCache.addAll(recordedNoOp);
            recordedModified.clear();
            recordedNoOp.clear();
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            log(label + " in " + ms + "ms (modified=" + mods.size() + ", noop=" + noops.size() + ", order=" + orderSet.size() + ")");
        } catch (Throwable t) {
            log("Failed to save Mixin cache: " + t);
        }
    }

    public static byte[] transformClassBytesCached(Object transformer, String name, String transformedName, byte[] raw) throws Throwable {
        if (mixinCacheLoaded && mixinSelected) {
            byte[] hit = mixinByteCache.get(name);
            if (hit != null) {
                statMixinHits.incrementAndGet();
                return hit;
            }
            if (raw != null && mixinNoOpCache.contains(name)) {
                statMixinNoOpHits.incrementAndGet();
                return raw;
            }
            statMixinMisses.incrementAndGet();
        }
        java.lang.reflect.Method m = mixinTransformMethod;
        if (m == null) {
            Class<?> iface = Class.forName("org.spongepowered.asm.mixin.transformer.IMixinTransformer", true, transformer.getClass().getClassLoader());
            m = iface.getMethod("transformClassBytes", String.class, String.class, byte[].class);
            m.setAccessible(true);
            mixinTransformMethod = m;
        }
        byte[] res;
        try {
            res = (byte[]) m.invoke(transformer, name, transformedName, raw);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            throw ite.getCause() != null ? ite.getCause() : ite;
        }
        if (!mixinSelected && name != null && name.equals("net.minecraft.client.main.Main")) {
            CompletableFuture<Void> lf = mixinCacheLoadFuture;
            if (lf != null && !lf.isDone()) {
                try { lf.get(); } catch (Throwable ignored) {}
            }
            mixinSelected = true;
            if (mixinCacheLoaded) {
                startParallelClassPredefine();
            }
        }
        if (name != null && !mixinByteCache.containsKey(name) && !mixinNoOpCache.contains(name)) {
            boolean recorded = false;
            if (raw != null && (res == raw || Arrays.equals(res, raw))) {
                recordedNoOp.add(name);
                recordedOrder.add(name);
                recorded = true;
            } else if (res != null
                    && !containsAscii(res, "org/spongepowered/asm/synthetic/")
                    && !containsAscii(res, "mixinextras/sugar/impl/ref/generated/")
                    && !containsAscii(res, "com/llamalad7/mixinextras/sugar/ref/")
                    && !containsAscii(res, "$md$")
                    && !containsAscii(res, "mixinextras$bridge$")) {
                recordedModified.put(name, res);
                recordedOrder.add(name);
                recorded = true;
            }
            if (recorded && mixinCacheLoaded && mixinSelected) {
                scheduleIncrementalMixinSave();
            }
        }
        return res;
    }

    private static void startParallelClassPredefine() {
        if (predefineStarted) return;
        synchronized (BootAgent.class) {
            if (predefineStarted) return;
            predefineStarted = true;
        }
        Thread coord = new Thread(() -> {
            long t0 = System.nanoTime();
            try {
                for (int i = 0; i < 50 && knotLoaderRef == null; i++) {
                    Thread.sleep(5);
                }
                final ClassLoader cl = knotLoaderRef;
                if (cl == null) return;
                List<String> names = mixinLoadOrder;
                if (names == null || names.isEmpty()) {
                    names = new ArrayList<>(mixinByteCache.size() + mixinNoOpCache.size());
                    names.addAll(mixinByteCache.keySet());
                    names.addAll(mixinNoOpCache);
                }
                final int total = names.size();
                final AtomicInteger idx = new AtomicInteger(0);
                final AtomicInteger ok = new AtomicInteger(0);
                int threads = 6;
                final List<String> finalNames = names;
                ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                    Thread w = new Thread(r, "BootAgent-PreDefine");
                    w.setDaemon(true);
                    w.setPriority(Thread.NORM_PRIORITY - 1);
                    return w;
                });
                List<Future<?>> futs = new ArrayList<>(threads);
                for (int t = 0; t < threads; t++) {
                    futs.add(pool.submit(() -> {
                        while (cacheActive) {
                            int i = idx.getAndIncrement();
                            if (i >= total) break;
                            String cn = finalNames.get(i);
                            if (cn.startsWith("java.") || cn.startsWith("javax.") || cn.startsWith("jdk.")
                                    || cn.startsWith("sun.") || cn.startsWith("org.lwjgl.")
                                    || cn.contains("_generated_") || cn.contains(".generated.")) continue;
                            ConcurrentHashMap<String, EntryLoc> pidx = primaryIndex;
                            if (pidx == null || !pidx.containsKey(cn.replace('.', '/') + ".class")) continue;
                            try {
                                cl.loadClass(cn);
                                ok.incrementAndGet();
                            } catch (Throwable ignored) {}
                        }
                    }));
                }
                for (Future<?> f : futs) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
                pool.shutdown();
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                log("Parallel pre-defined " + ok.get() + "/" + total + " classes in " + ms + "ms (6 threads)");
            } catch (Throwable ignored) {}
        }, "BootAgent-PreDefineCoord");
        coord.setDaemon(true);
        coord.start();
    }

    private static boolean containsAscii(byte[] hay, String needle) {
        int nLen = needle.length();
        int limit = hay.length - nLen;
        if (limit < 0) return false;
        byte first = (byte) needle.charAt(0);
        outer:
        for (int i = 0; i <= limit; i++) {
            if (hay[i] != first) continue;
            for (int j = 1; j < nLen; j++) {
                if (hay[i + j] != (byte) needle.charAt(j)) continue outer;
            }
            return true;
        }
        return false;
    }

    private static void scheduleCacheCleanup() {
        Thread cleaner = new Thread(() -> {
            try {
                Thread.sleep(65_000L);
                cacheActive = false;
                ConcurrentHashMap<String, EntryLoc> idx = primaryIndex;
                if (idx != null) {
                    for (EntryLoc loc : idx.values()) {
                        loc.cachedBytes = null;
                    }
                }
                for (Map<String, EntryLoc> m : preScannedJars.values()) {
                    for (EntryLoc loc : m.values()) {
                        loc.cachedBytes = null;
                    }
                }
                preScannedJars.clear();
                mixinByteCache.clear();
                mixinNoOpCache.clear();
                mixinLoadOrder = Collections.emptyList();
                recordedModified.clear();
                recordedNoOp.clear();
                recordedOrder.clear();
            } catch (InterruptedException ignored) {}
        }, "BootAgent-CacheCleaner");
        cleaner.setDaemon(true);
        cleaner.start();
    }

    private static void log(String msg) {
        long ms = (System.nanoTime() - START_NANOS) / 1_000_000L;
        System.out.println("[BootAgent +" + ms + "ms] " + msg);
    }

    private static void loadBootHooksBytes() {
        try (InputStream is = BootAgent.class.getResourceAsStream("/boothooks/BootHooks.class")) {
            if (is != null) {
                bootHooksBytes = is.readAllBytes();
            }
        } catch (Throwable t) {
            log("Failed to load BootHooks bytes: " + t);
        }
    }

    private static void ensureBootHooksInLoader(ClassLoader loader) {
        if (hooksDefinedInKnot || loader == null || bootHooksBytes == null) return;
        synchronized (BootAgent.class) {
            if (hooksDefinedInKnot) return;
            try {
                java.lang.reflect.Method m = loader.getClass().getMethod(
                    "defineClassFwd", String.class, byte[].class, int.class, int.class, CodeSource.class
                );
                m.setAccessible(true);
                m.invoke(loader, "boothooks.BootHooks", bootHooksBytes, 0, bootHooksBytes.length, null);
                hooksDefinedInKnot = true;
            } catch (Throwable t) {
                log("Failed to define BootHooks in " + loader + ": " + t);
            }
        }
    }

    private static void startParallelJarPrescan() {
        Thread t = new Thread(() -> {
            try {
                List<Path> jars = new ArrayList<>(180);
                Path modsDir = Paths.get("mods").toAbsolutePath().normalize();
                if (Files.isDirectory(modsDir)) {
                    try (DirectoryStream<Path> ds = Files.newDirectoryStream(modsDir, "*.jar")) {
                        for (Path p : ds) {
                            if (Files.isRegularFile(p)) jars.add(p.toAbsolutePath().normalize());
                        }
                    }
                }
                // Include Fabric processedMods (nested Jar-in-Jar mods like Fabric API, Kotlin, C2ME, MixinExtras)
                Path processedDir = Paths.get(".fabric", "processedMods").toAbsolutePath().normalize();
                if (Files.isDirectory(processedDir)) {
                    try (DirectoryStream<Path> ds = Files.newDirectoryStream(processedDir, "*.jar")) {
                        for (Path p : ds) {
                            if (Files.isRegularFile(p)) jars.add(p.toAbsolutePath().normalize());
                        }
                    }
                }
                // Also include ONLY the newest Fabric remapped intermediary client jar (never raw obfuscated client.jar!)
                Path remappedDir = Paths.get(".fabric", "remappedJars").toAbsolutePath().normalize();
                if (Files.isDirectory(remappedDir)) {
                    try (java.util.stream.Stream<Path> walk = Files.walk(remappedDir, 3)) {
                        walk.filter(p -> p.getFileName().toString().endsWith("-intermediary.jar") && Files.isRegularFile(p))
                            .max(Comparator.comparingLong(p -> {
                                try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0L; }
                            }))
                            .ifPresent(p -> jars.add(p.toAbsolutePath().normalize()));
                    }
                }
                // Also include classpath library JARs (Guava, Gson, FastUtil, DFU, Authlib, LWJGL, Netty) — skip raw obfuscated minecraft-*-client.jar
                String cp = System.getProperty("java.class.path");
                if (cp != null && !cp.isEmpty()) {
                    for (String entry : cp.split(File.pathSeparator)) {
                        if (entry.endsWith(".jar")) {
                            Path p = Paths.get(entry).toAbsolutePath().normalize();
                            String fn = p.getFileName().toString();
                            if (fn.startsWith("minecraft-") && fn.endsWith("-client.jar")) continue;
                            if (Files.isRegularFile(p)) {
                                jars.add(p);
                            }
                        }
                    }
                }
                int threads = Math.min(12, Math.max(4, Runtime.getRuntime().availableProcessors() - 2));
                ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                    Thread w = new Thread(r, "BootAgent-JarIndex");
                    w.setDaemon(true);
                    w.setPriority(Thread.NORM_PRIORITY);
                    return w;
                });
                // Wave 0 + Wave 1 combined: Pre-open READ_ONLY ZipFileSystems for mods/*.jar AND processedMods/*.jar AND index all JARs concurrently!
                List<Path> fsJars = new ArrayList<>(360);
                if (Files.isDirectory(modsDir)) {
                    try (DirectoryStream<Path> ds = Files.newDirectoryStream(modsDir, "*.jar")) {
                        for (Path p : ds) {
                            if (Files.isRegularFile(p)) fsJars.add(p);
                        }
                    }
                }
                if (Files.isDirectory(processedDir)) {
                    try (DirectoryStream<Path> ds = Files.newDirectoryStream(processedDir, "*.jar")) {
                        for (Path p : ds) {
                            if (Files.isRegularFile(p)) fsJars.add(p);
                        }
                    }
                }
                List<Future<?>> futs = new ArrayList<>(jars.size() + fsJars.size());
                for (Path p : fsJars) {
                    futs.add(pool.submit(() -> preOpenReadOnlyJarFs(p)));
                }
                for (Path p : jars) {
                    futs.add(pool.submit(() -> indexJarFile(p)));
                }
                for (Future<?> f : futs) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
                // Wave 2: Parallel pre-decompression of .class bytes for ALL mod JARs + remapped MC jar into classByteCache
                jars.sort((a, b) -> {
                    try { return Long.compare(Files.size(b), Files.size(a)); } catch (IOException e) { return 0; }
                });
                List<Future<?>> preFuts = new ArrayList<>(jars.size());
                for (Path p : jars) {
                    preFuts.add(pool.submit(() -> preDecompressClasses(p)));
                }
                for (Future<?> f : preFuts) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
                pool.shutdown();
            } catch (Throwable ignored) {}
        }, "BootAgent-PrescanCoord");
        t.setDaemon(true);
        t.start();
    }

    private static void preDecompressClasses(Path realPath) {
        if (!cacheActive) return;
        String fn = realPath.getFileName().toString();
        // Skip giant non-critical-path libraries (~60MB of GraalJS/Truffle/ICU4J/PostHog/MongoDB) to avoid CPU & GC pressure during boot
        if (fn.startsWith("org_graalvm_") || fn.startsWith("com_ibm_icu_") || fn.startsWith("com_posthog_")
                || fn.startsWith("org_mongodb_") || fn.contains("jgraphx") || fn.contains("jgrapht")) {
            return;
        }
        Map<String, EntryLoc> map = preScannedJars.get(realPath);
        if (map == null) return;
        for (Map.Entry<String, EntryLoc> e : map.entrySet()) {
            if (!cacheActive) return;
            String key = e.getKey();
            if (!key.endsWith(".class")) continue;
            EntryLoc loc = e.getValue();
            if (loc.cachedBytes != null) continue;
            try {
                ZipEntry ze = loc.zip.getEntry(loc.zipEntryName);
                if (ze != null && ze.getSize() > 0 && ze.getSize() < 131072) {
                    try (InputStream is = loc.zip.getInputStream(ze)) {
                        loc.cachedBytes = is.readAllBytes();
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static Map<String, EntryLoc> indexJarFile(Path realPath) {
        Map<String, EntryLoc> existing = preScannedJars.get(realPath);
        if (existing != null) return existing;
        try {
            ZipFile zf = new ZipFile(realPath.toFile());
            String urlStr = realPath.toUri().toURL().toExternalForm();
            String prefix = "jar:" + urlStr + "!/";
            Map<String, EntryLoc> map = new HashMap<>(512);
            Map<String, Integer> mrVer = null;

            // Check if Multi-Release: true in MANIFEST.MF
            boolean isMR = false;
            ZipEntry mf = zf.getEntry("META-INF/MANIFEST.MF");
            if (mf != null) {
                try (InputStream is = zf.getInputStream(mf)) {
                    String mft = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    if (mft.contains("Multi-Release: true")) {
                        isMR = true;
                        mrVer = new HashMap<>();
                    }
                } catch (Throwable ignored) {}
            }

            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (ze.isDirectory()) continue;
                String n = ze.getName();
                map.putIfAbsent(n, new EntryLoc(zf, prefix, n));
                if (isMR && n.startsWith("META-INF/versions/")) {
                    int slash = n.indexOf('/', 18);
                    if (slash > 18 && slash + 1 < n.length()) {
                        try {
                            int v = Integer.parseInt(n.substring(18, slash));
                            if (v <= 21) {
                                String baseName = n.substring(slash + 1);
                                Integer prevV = mrVer.get(baseName);
                                if (prevV == null || v > prevV) {
                                    mrVer.put(baseName, v);
                                    map.put(baseName, new EntryLoc(zf, prefix, n));
                                }
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            Map<String, EntryLoc> prev = preScannedJars.putIfAbsent(realPath, map);
            if (prev != null) {
                try { zf.close(); } catch (IOException ignored) {}
                return prev;
            }
            return map;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void onInitUrlLoader(Object loader, URL[] urls) {
        ConcurrentHashMap<String, EntryLoc> idx = loaderIndices.computeIfAbsent(loader, k -> new ConcurrentHashMap<>(131072));
        if (primaryIndex == null) primaryIndex = idx;
        if (urls != null) {
            for (URL u : urls) {
                onAddUrl(loader, u);
            }
        }
    }

    public static void onAddUrl(Object loader, URL url) {
        if (url == null) return;
        ConcurrentHashMap<String, EntryLoc> idx = loaderIndices.computeIfAbsent(loader, k -> new ConcurrentHashMap<>(262144));
        if (primaryIndex == null) primaryIndex = idx;
        try {
            if ("file".equals(url.getProtocol())) {
                Path p = Paths.get(url.toURI()).toAbsolutePath().normalize();
                if (p.getFileName().toString().endsWith(".jar")) {
                    Map<String, EntryLoc> entries = indexJarFile(p);
                    if (entries != null) {
                        for (Map.Entry<String, EntryLoc> e : entries.entrySet()) {
                            idx.putIfAbsent(e.getKey(), e.getValue());
                        }
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {}
        loaderHasUnindexed.put(loader, Boolean.TRUE);
    }

    public static URL findResourceFast(Object loader, String name) {
        if (name == null) return null;
        ConcurrentHashMap<String, EntryLoc> idx = loaderIndices.get(loader);
        if (idx == null) {
            statFallbacks.incrementAndGet();
            return FALLBACK_URL;
        }
        String key = name.startsWith("/") ? name.substring(1) : name;
        EntryLoc loc = idx.get(key);
        if (loc != null) {
            statHits.incrementAndGet();
            try {
                return new URL(loc.jarUrlPrefix + loc.zipEntryName);
            } catch (MalformedURLException e) {
                return FALLBACK_URL;
            }
        }
        if (Boolean.TRUE.equals(loaderHasUnindexed.get(loader))) {
            statFallbacks.incrementAndGet();
            return FALLBACK_URL;
        }
        statMisses.incrementAndGet();
        return null;
    }

    public static byte[] getClassBytesFast(String className) {
        if (className == null) return null;
        ConcurrentHashMap<String, EntryLoc> idx = primaryIndex;
        if (idx == null) return null;
        String fileName = className.replace('.', '/') + ".class";
        EntryLoc loc = idx.get(fileName);
        if (loc == null) return null;
        byte[] cached = loc.cachedBytes;
        if (cached != null) {
            statByteCacheHits.incrementAndGet();
            return cached;
        }
        try {
            ZipEntry ze = loc.zip.getEntry(loc.zipEntryName);
            if (ze == null) return null;
            byte[] bytes;
            try (InputStream is = loc.zip.getInputStream(ze)) {
                bytes = is.readAllBytes();
            }
            if (cacheActive && bytes.length < 262144) {
                loc.cachedBytes = bytes;
            }
            statByteHits.incrementAndGet();
            return bytes;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void installBytecodePatches(Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (className == null) return null;
                if (knotLoaderRef == null && loader != null && loader.getClass().getName().endsWith("KnotClassLoader")) {
                    knotLoaderRef = loader;
                }
                try {
                    if ("net/fabricmc/loader/impl/util/FileSystemUtil".equals(className)) {
                        log("Patched Fabric FileSystemUtil (cache READ_ONLY ZipFileSystems)");
                        return patchFileSystemUtil(classfileBuffer);
                    }
                    if ("net/fabricmc/loader/impl/util/LoaderUtil".equals(className)) {
                        log("Patched Fabric LoaderUtil.normalizeExistingPath0 (skip toRealPath syscall)");
                        return patchLoaderUtil(classfileBuffer);
                    }
                    if ("net/fabricmc/loader/impl/launch/knot/KnotClassLoader$DynamicURLClassLoader".equals(className)) {
                        return patchDynamicUrlClassLoader(classfileBuffer);
                    }
                    if ("net/fabricmc/loader/impl/launch/knot/KnotClassDelegate".equals(className)) {
                        return patchKnotClassDelegate(classfileBuffer);
                    }
                    if (className.endsWith("/jankson/Jankson")) {
                        log("Patched Jankson.load(InputStream): " + className);
                        return patchJankson(classfileBuffer);
                    }
                    if ("com/bedrockk/molang/parser/tokenizer/TokenType".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched MoLang TokenType.bySymbol");
                        return patchTokenType(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/client/render/models/blockbench/bedrock/animation/BedrockAnimationRepository".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Index stats so far: hits=" + statHits.get() + ", fastMisses=" + statMisses.get()
                            + ", fallbacks=" + statFallbacks.get() + ", classByteHits=" + statByteHits.get()
                            + ", byteCacheHits=" + statByteCacheHits.get());
                        return patchBedrockAnimationRepo(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/battles/ShowdownThread".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched Cobblemon ShowdownThread (async)");
                        return patchShowdownThread(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/client/render/models/blockbench/repository/VaryingModelRepository".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched Cobblemon VaryingModelRepository.reload (parallel)");
                        return patchVaryingModelRepo(classfileBuffer);
                    }
                    if ("traben/entity_model_features/EMFManager".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched EMFManager.setupAnimationsFromJemToModel (sequential background offload)");
                        return patchEmfManager(classfileBuffer);
                    }
                    if ("me/shedaniel/autoconfig/serializer/JanksonConfigSerializer".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched JanksonConfigSerializer.serialize (async)");
                        return patchJanksonConfigSerializer(classfileBuffer);
                    }
                    if ("net/minecraft/class_425".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        preInitMaterialIconsAsync(loader);
                        log("Patched SplashOverlay fast fade-out");
                        return patchSplashOverlay(classfileBuffer);
                    }
                    if ("net/irisshaders/iris/Iris".equals(className)) {
                        log("Patched Iris.onLoadingComplete (defer shader pipeline until world join)");
                        return patchIrisLoadingComplete(classfileBuffer);
                    }
                    if ("net/minecraft/class_6396".equals(className)) {
                        log("Patched SystemReport (skip OSHI WMI/PerfOS stall)");
                        return patchSystemReport(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/fabric/client/CobblemonFabricClient$onInitializeClient$3".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched CobblemonFabricClient reload listener (overlap reloadCodedAssets with prepare)");
                        return patchCobblemonReloadListener(classfileBuffer);
                    }
                    if ("com/teamresourceful/resourcefullib/client/highlights/HighlightHandler".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched ResourcefulLib HighlightHandler.apply (async)");
                        return patchHighlightHandler(classfileBuffer);
                    }
                    if ("net/minecraft/class_4970$class_4971".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched BlockStateBase for lazy MoreCulling shape cache");
                        return patchBlockStateBaseMoreCulling(classfileBuffer);
                    }
                    if ("net/minecraft/class_310".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        return patchMinecraftMoreCulling(classfileBuffer);
                    }
                    if ("com/gitlab/srcmc/rctmod/api/service/TrainerManager".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched RCTmod TrainerManager.forceReload (parallel 12-thread trainer loading)");
                        return patchRctTrainerManager(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/battles/runner/graal/GraalShowdownService$createContext$1".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched GraalShowdownService checkAccess (NTFS path cache)");
                        return patchShowdownCheckAccess(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/api/data/JsonDataRegistry".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched Cobblemon JsonDataRegistry.reload (parallel JSON parsing)");
                        return patchCobblemonJsonDataRegistry(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/Cobblemon".equals(className)) {
                        log("Patched Cobblemon dummy Showdown battle (skip startup dummy battle)");
                        return patchCobblemonDummyBattle(classfileBuffer);
                    }
                    if ("com/necro/raid/dens/common/reloaders/RaidBossReloadImpl".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched RaidDens RaidBossReloadImpl.load (parallel 12-thread boss loading)");
                        return patchRaidBossReloadImpl(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/data/CobblemonDataProvider$ServerResourceReloader".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched Cobblemon ServerResourceReloader (overlap into prepare phase)");
                        return patchCobblemonServerReloader(classfileBuffer);
                    }
                    if ("net/irisshaders/iris/pipeline/transform/TransformPatcher".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched Iris TransformPatcher.transformInternal (persistent GLSL disk cache)");
                        return patchIrisTransformPatcher(classfileBuffer);
                    }
                    if ("net/minecraft/class_3515".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched NetworkEncryptionUtils.generateServerKeyPair (pre-generated async)");
                        return patchNetworkEncryptionUtils(classfileBuffer);
                    }
                    if ("com/cobblemon/mod/common/api/spawning/detail/SpawnPool".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched Cobblemon SpawnPool.onServerLoad (12-thread parallel)");
                        return patchCobblemonSpawnPool(classfileBuffer);
                    }
                    if ("net/minecraft/class_4309".equals(className)) {
                        ensureBootHooksInLoader(loader);
                        log("Patched vanilla JsonDataLoader.load (12-thread parallel recipes/advancements/loot)");
                        return patchVanillaJsonDataLoader(classfileBuffer);
                    }
                } catch (Throwable t) {
                    log("Failed to patch " + className + ": " + t);
                }
                return null;
            }
        }, false);
    }

    private static final ConcurrentHashMap<String, FileSystem> cachedJarFs = new ConcurrentHashMap<>(256);

    private static void preOpenReadOnlyJarFs(Path p) {
        try {
            URI uri = p.toAbsolutePath().normalize().toUri();
            URI jarUri = new URI("jar:" + uri.getScheme(), uri.getHost(), uri.getPath(), uri.getFragment());
            String key = jarUri.toString().toLowerCase(Locale.ROOT);
            cachedJarFs.computeIfAbsent(key, k -> {
                try {
                    return FileSystems.newFileSystem(jarUri, Collections.emptyMap());
                } catch (FileSystemAlreadyExistsException e) {
                    try { return FileSystems.getFileSystem(jarUri); } catch (Throwable ignored) { return null; }
                } catch (Throwable ignored) {
                    return null;
                }
            });
        } catch (Throwable ignored) {}
    }

    public static FileSystem getCachedReadOnlyJarFs(URI uri, Object accessMode) {
        if (!cacheActive || uri == null || accessMode == null) return null;
        if (!"READ_ONLY".equals(accessMode.toString())) return null;
        try {
            URI jarUri = new URI("jar:" + uri.getScheme(), uri.getHost(), uri.getPath(), uri.getFragment());
            String key = jarUri.toString().toLowerCase(Locale.ROOT);
            FileSystem fs = cachedJarFs.get(key);
            if (fs != null && fs.isOpen()) return fs;
            fs = cachedJarFs.computeIfAbsent(key, k -> {
                try {
                    return FileSystems.newFileSystem(jarUri, Collections.emptyMap());
                } catch (FileSystemAlreadyExistsException e) {
                    try { return FileSystems.getFileSystem(jarUri); } catch (Throwable ignored) { return null; }
                } catch (Throwable ignored) {
                    return null;
                }
            });
            if (fs != null && fs.isOpen()) return fs;
        } catch (Throwable ignored) {}
        return null;
    }

    private static byte[] patchLoaderUtil(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("normalizeExistingPath0".equals(name) && "(Ljava/nio/file/Path;)Ljava/nio/file/Path;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/nio/file/Path", "toAbsolutePath", "()Ljava/nio/file/Path;", true);
                            target.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/nio/file/Path", "normalize", "()Ljava/nio/file/Path;", true);
                            target.visitInsn(Opcodes.ARETURN);
                            target.visitMaxs(1, 1);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchFileSystemUtil(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("getJarFileSystem".equals(name)
                        && "(Ljava/net/URI;Lnet/fabricmc/loader/impl/util/FileSystemUtil$AccessMode;)Lnet/fabricmc/loader/impl/util/FileSystemUtil$FileSystemDelegate;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "bootagent/BootAgent", "getCachedReadOnlyJarFs",
                                "(Ljava/net/URI;Ljava/lang/Object;)Ljava/nio/file/FileSystem;", false);
                            mv.visitInsn(Opcodes.DUP);
                            Label miss = new Label();
                            mv.visitJumpInsn(Opcodes.IFNULL, miss);
                            mv.visitTypeInsn(Opcodes.NEW, "net/fabricmc/loader/impl/util/FileSystemUtil$FileSystemDelegate");
                            mv.visitInsn(Opcodes.DUP_X1);
                            mv.visitInsn(Opcodes.SWAP);
                            mv.visitInsn(Opcodes.ICONST_0);
                            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/fabricmc/loader/impl/util/FileSystemUtil$FileSystemDelegate",
                                "<init>", "(Ljava/nio/file/FileSystem;Z)V", false);
                            mv.visitInsn(Opcodes.ARETURN);
                            mv.visitLabel(miss);
                            mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[]{"java/nio/file/FileSystem"});
                            mv.visitInsn(Opcodes.POP);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchDynamicUrlClassLoader(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("<init>".equals(name) && "([Ljava/net/URL;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "bootagent/BootAgent", "onInitUrlLoader", "(Ljava/lang/Object;[Ljava/net/URL;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                if ("addURL".equals(name) && "(Ljava/net/URL;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "bootagent/BootAgent", "onAddUrl", "(Ljava/lang/Object;Ljava/net/URL;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }

            @Override
            public void visitEnd() {
                MethodVisitor mv = super.visitMethod(Opcodes.ACC_PUBLIC, "findResource", "(Ljava/lang/String;)Ljava/net/URL;", null, null);
                mv.visitCode();
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "bootagent/BootAgent", "findResourceFast", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/net/URL;", false);
                mv.visitVarInsn(Opcodes.ASTORE, 2);
                mv.visitVarInsn(Opcodes.ALOAD, 2);
                mv.visitFieldInsn(Opcodes.GETSTATIC, "bootagent/BootAgent", "FALLBACK_URL", "Ljava/net/URL;");
                Label fallback = new Label();
                mv.visitJumpInsn(Opcodes.IF_ACMPEQ, fallback);
                mv.visitVarInsn(Opcodes.ALOAD, 2);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitLabel(fallback);
                mv.visitFrame(Opcodes.F_APPEND, 1, new Object[]{"java/net/URL"}, 0, null);
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/net/URLClassLoader", "findResource", "(Ljava/lang/String;)Ljava/net/URL;", false);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(2, 3);
                mv.visitEnd();
                super.visitEnd();
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchKnotClassDelegate(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("getRawClassByteArray".equals(name) && "(Ljava/lang/String;Z)[B".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "bootagent/BootAgent", "getClassBytesFast", "(Ljava/lang/String;)[B", false);
                            mv.visitInsn(Opcodes.DUP);
                            Label miss = new Label();
                            mv.visitJumpInsn(Opcodes.IFNULL, miss);
                            mv.visitInsn(Opcodes.ARETURN);
                            mv.visitLabel(miss);
                            mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[]{"[B"});
                            mv.visitInsn(Opcodes.POP);
                        }
                    };
                }
                if ("getPostMixinClassByteArray".equals(name) && "(Ljava/lang/String;Z)[B".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                            if (opcode == Opcodes.INVOKEINTERFACE
                                    && "org/spongepowered/asm/mixin/transformer/IMixinTransformer".equals(owner)
                                    && "transformClassBytes".equals(mName)
                                    && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(mDesc)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "bootagent/BootAgent", "transformClassBytesCached",
                                    "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B", false);
                                return;
                            }
                            super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchJankson(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("load".equals(name) && descriptor.startsWith("(Ljava/io/InputStream;)")) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            Label skip = new Label();
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitJumpInsn(Opcodes.IFNULL, skip);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/io/BufferedInputStream");
                            mv.visitJumpInsn(Opcodes.IFNE, skip);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/io/ByteArrayInputStream");
                            mv.visitJumpInsn(Opcodes.IFNE, skip);
                            mv.visitTypeInsn(Opcodes.NEW, "java/io/BufferedInputStream");
                            mv.visitInsn(Opcodes.DUP);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitLdcInsn(65536);
                            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/BufferedInputStream", "<init>", "(Ljava/io/InputStream;I)V", false);
                            mv.visitVarInsn(Opcodes.ASTORE, 1);
                            mv.visitLabel(skip);
                            mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchTokenType(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("bySymbol".equals(name) && "(Ljava/lang/String;)Lcom/bedrockk/molang/parser/tokenizer/TokenType;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitFieldInsn(Opcodes.GETSTATIC, "com/bedrockk/molang/parser/tokenizer/TokenType", "$VALUES", "[Lcom/bedrockk/molang/parser/tokenizer/TokenType;");
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "tokenTypeBySymbol", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", false);
                            target.visitTypeInsn(Opcodes.CHECKCAST, "com/bedrockk/molang/parser/tokenizer/TokenType");
                            target.visitInsn(Opcodes.ARETURN);
                            target.visitMaxs(2, 1);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchBedrockAnimationRepo(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("loadAnimations".equals(name) && "(Lnet/minecraft/class_3300;Ljava/util/List;)V".equals(descriptor)) {
                    String owner = "com/cobblemon/mod/common/client/render/models/blockbench/bedrock/animation/BedrockAnimationRepository";
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitVarInsn(Opcodes.ALOAD, 2);
                            target.visitFieldInsn(Opcodes.GETSTATIC, owner, "gson", "Lcom/google/gson/Gson;");
                            target.visitFieldInsn(Opcodes.GETSTATIC, owner, "animationGroups", "Ljava/util/Map;");
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "loadAnimationsParallel", "(Ljava/lang/Object;Ljava/util/List;Ljava/lang/Object;Ljava/util/Map;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(4, 3);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchShowdownThread(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final String owner = "com/cobblemon/mod/common/battles/ShowdownThread";
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("launch".equals(name) && "()V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "start", "()V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(1, 1);
                            target.visitEnd();
                        }
                    };
                }
                if ("queue".equals(name) && "(Lkotlin/jvm/functions/Function1;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitFieldInsn(Opcodes.GETFIELD, owner, "latch", "Ljava/util/concurrent/CountDownLatch;");
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitFieldInsn(Opcodes.GETFIELD, owner, "whenReady", "Ljava/util/Queue;");
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "showdownQueue", "(Ljava/lang/Object;Ljava/util/concurrent/CountDownLatch;Ljava/util/Queue;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(3, 2);
                            target.visitEnd();
                        }
                    };
                }
                if ("run".equals(name) && "()V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitFieldInsn(Opcodes.GETFIELD, owner, "whenReady", "Ljava/util/Queue;");
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "showdownDrainReady", "(Ljava/util/Queue;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchVaryingModelRepo(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("reload".equals(name) && "(Lnet/minecraft/class_3300;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "reloadVaryingModelsParallel", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(2, 2);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchEmfManager(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("setupAnimationsFromJemToModel".equals(name)
                        && "(Ltraben/entity_model_features/models/jem_objects/EMFJemData;Ltraben/entity_model_features/models/parts/EMFModelPartRoot;I)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            Label runSync = new Label();
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitVarInsn(Opcodes.ALOAD, 2);
                            mv.visitVarInsn(Opcodes.ILOAD, 3);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "tryOffloadEmfAnimations",
                                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;I)Z", false);
                            mv.visitJumpInsn(Opcodes.IFEQ, runSync);
                            mv.visitInsn(Opcodes.RETURN);
                            mv.visitLabel(runSync);
                            mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static void preInitMaterialIconsAsync(final ClassLoader loader) {
        if (loader == null) return;
        Thread t = new Thread(() -> {
            try {
                Class.forName("de.keksuccino.fancymenu.util.rendering.ui.icon.MaterialIcons", true, loader);
            } catch (Throwable ignored) {}
        }, "BootAgent-MaterialIcons");
        t.setDaemon(true);
        t.start();
    }

    private static byte[] patchJanksonConfigSerializer(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("serialize".equals(name) && "(Lme/shedaniel/autoconfig/ConfigData;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            Label runSync = new Label();
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "tryOffloadJanksonSerialize",
                                "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                            mv.visitJumpInsn(Opcodes.IFEQ, runSync);
                            mv.visitInsn(Opcodes.RETURN);
                            mv.visitLabel(runSync);
                            mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchSplashOverlay(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, 0);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("method_25394".equals(name)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitLdcInsn(Object value) {
                            if (value instanceof Float) {
                                float f = (Float) value;
                                if (f == 1000.0f || f == 500.0f) {
                                    super.visitLdcInsn(10.0f);
                                    return;
                                }
                            }
                            super.visitLdcInsn(value);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchIrisLoadingComplete(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, 0);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("onLoadingComplete".equals(name) && "()V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(0, 0);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchSystemReport(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, 0);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("method_37128".equals(name) && "(Loshi/SystemInfo;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(0, 2);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchCobblemonReloadListener(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("method_25931".equals(name) && descriptor.startsWith("(Lnet/minecraft/class_3302$class_4045;Lnet/minecraft/class_3300;")) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitVarInsn(Opcodes.ALOAD, 2);
                            target.visitVarInsn(Opcodes.ALOAD, 3);
                            target.visitVarInsn(Opcodes.ALOAD, 4);
                            target.visitVarInsn(Opcodes.ALOAD, 5);
                            target.visitVarInsn(Opcodes.ALOAD, 6);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "cobblemonReloadAsync",
                                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
                                false);
                            target.visitInsn(Opcodes.ARETURN);
                            target.visitMaxs(6, 7);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchHighlightHandler(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("apply".equals(name) && "(Ljava/util/Map;Lnet/minecraft/class_3300;Lnet/minecraft/class_3695;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            Label runSync = new Label();
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitVarInsn(Opcodes.ALOAD, 2);
                            mv.visitVarInsn(Opcodes.ALOAD, 3);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "tryOffloadHighlightApply",
                                "(Ljava/lang/Object;Ljava/util/Map;Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                            mv.visitJumpInsn(Opcodes.IFEQ, runSync);
                            mv.visitInsn(Opcodes.RETURN);
                            mv.visitLabel(runSync);
                            mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchBlockStateBaseMoreCulling(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("moreculling$getFaceCullingShape".equals(name) && "(Lnet/minecraft/class_2350;)Lnet/minecraft/class_265;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            Label ready = new Label();
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitFieldInsn(Opcodes.GETFIELD, "net/minecraft/class_4970$class_4971", "bootagent$cullReady", "Z");
                            mv.visitJumpInsn(Opcodes.IFNE, ready);
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "ensureMoreCullingShape", "(Ljava/lang/Object;)V", false);
                            mv.visitLabel(ready);
                            mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                        }
                    };
                }
                return mv;
            }

            @Override
            public void visitEnd() {
                super.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_VOLATILE, "bootagent$cullReady", "Z", null, null).visitEnd();
                super.visitEnd();
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchMinecraftMoreCulling(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final boolean[] patched = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                final MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (name.contains("moreculling$onBlockRenderManagerInitialized$1") && "(Lnet/minecraft/class_3300;)V".equals(descriptor)) {
                    patched[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks", "moreCullingResetShapes", "()V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(0, 1);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        if (patched[0]) {
            log("Patched MinecraftClient MoreCulling eager shape cache reload");
            return cw.toByteArray();
        }
        return null;
    }

    private static void installStartupNetworkGuard() {
        System.setProperty("sun.net.client.defaultConnectTimeout", "2500");
        System.setProperty("sun.net.client.defaultReadTimeout", "2500");

        final ProxySelector defaultSelector = ProxySelector.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                if (uri != null && uri.getHost() != null) {
                    String host = uri.getHost().toLowerCase(Locale.ROOT);
                    long elapsedSec = (System.nanoTime() - START_NANOS) / 1_000_000_000L;

                    if (elapsedSec < 60 && host.equals("bugs.mojang.com")) {
                        return Collections.singletonList(
                            new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1))
                        );
                    }

                    boolean allowed = false;
                    for (String a : ALLOWED_HOST_SUBSTRINGS) {
                        if (host.contains(a)) {
                            allowed = true;
                            break;
                        }
                    }
                    if (!allowed) {
                        for (String b : ALWAYS_BLOCKED_HOSTS) {
                            if (host.contains(b)) {
                                return Collections.singletonList(
                                    new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1))
                                );
                            }
                        }
                        if (elapsedSec < 60) {
                            for (String b : STARTUP_BLOCKED_HOSTS) {
                                if (host.contains(b)) {
                                    return Collections.singletonList(
                                        new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1))
                                    );
                                }
                            }
                        }
                    }
                }
                return defaultSelector != null ? defaultSelector.select(uri) : Collections.singletonList(Proxy.NO_PROXY);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                if (defaultSelector != null) {
                    defaultSelector.connectFailed(uri, sa, ioe);
                }
            }
        });
    }

    private static void startRenderThreadSampler() {
        Thread sampler = new Thread(() -> {
            Map<String, Integer> frameCounts = new HashMap<>();
            Map<String, Integer> topCounts = new HashMap<>();
            List<String> timeline = new ArrayList<>();
            int samples = 0;
            try {
                for (int i = 0; i < 900; i++) {
                    Thread.sleep(50);
                    Thread target = findTargetThread();
                    if (target == null) continue;
                    StackTraceElement[] st = target.getStackTrace();
                    if (st.length == 0) continue;
                    samples++;
                    String top = st[0].getClassName() + "." + st[0].getMethodName();
                    topCounts.merge(top, 1, Integer::sum);

                    String interesting = top;
                    for (StackTraceElement e : st) {
                        String cn = e.getClassName();
                        if (!cn.startsWith("java.") && !cn.startsWith("jdk.") && !cn.startsWith("sun.") && !cn.startsWith("com.sun.")) {
                            interesting = cn + "." + e.getMethodName() + ":" + e.getLineNumber();
                            break;
                        }
                    }
                    frameCounts.merge(interesting, 1, Integer::sum);
                    if (i % 10 == 0) {
                        long ms = (System.nanoTime() - START_NANOS) / 1_000_000L;
                        timeline.add(String.format("+%05dms [%s] %s", ms, target.getName(), interesting));
                    }
                    if (i > 0 && i % 80 == 0) {
                        writeProfile(samples, topCounts, frameCounts, timeline);
                    }
                }
            } catch (InterruptedException ignored) {}
            writeProfile(samples, topCounts, frameCounts, timeline);
        }, "BootAgent-Sampler");
        sampler.setDaemon(true);
        sampler.start();
    }

    private static Thread findTargetThread() {
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        Thread mainT = null;
        for (Thread t : all.keySet()) {
            String n = t.getName();
            if ("Render thread".equals(n)) return t;
            if ("main".equals(n)) mainT = t;
        }
        return mainT;
    }

    private static void writeProfile(int samples, Map<String, Integer> topCounts, Map<String, Integer> frameCounts, List<String> timeline) {
        try {
            Path out = Paths.get("logs", "boot_profile.txt");
            Files.createDirectories(out.getParent());
            try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(out))) {
                pw.println("Total samples (50ms each): " + samples);
                pw.println("\n=== TIMELINE (500ms intervals) ===");
                for (String s : timeline) pw.println(s);
                pw.println("\n=== TOP NON-JDK FRAMES ===");
                frameCounts.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(40)
                    .forEach(e -> pw.printf("%5.2fs (%3d) %s%n", e.getValue() * 0.05, e.getValue(), e.getKey()));
                pw.println("\n=== TOP RAW FRAMES ===");
                topCounts.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(25)
                    .forEach(e -> pw.printf("%5.2fs (%3d) %s%n", e.getValue() * 0.05, e.getValue(), e.getKey()));
            }
        } catch (IOException ignored) {}
    }

    // ==================== WAVE 1: WORLD-JOIN BYTECODE PATCHES ====================

    private static byte[] patchRctTrainerManager(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("apply".equals(name)
                        && "(Ljava/util/Map;Lnet/minecraft/class_3300;Lnet/minecraft/class_3695;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 2);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                    "prefetchRctTrainersAsync", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                if ("forceReload".equals(name) && "(Lnet/minecraft/class_3300;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                            if (opcode == Opcodes.INVOKEVIRTUAL && "reload".equals(mName)
                                    && "(Lnet/minecraft/class_3300;)V".equals(mDesc)) {
                                // Stack has: [this, resourceManager]; skip reload() if prefetch already ran it!
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                    "reloadRctIfNeeded", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                                return;
                            }
                            if (opcode == Opcodes.INVOKEVIRTUAL && "listTrainerTeams".equals(mName)
                                    && "(Lnet/minecraft/class_3262$class_7664;)V".equals(mDesc)) {
                                // Stack currently has: [this, ResourceOutput lambda]
                                // Pop lambda, push trainerMobs (local 3) and existingTrainers (local 2)
                                super.visitInsn(Opcodes.POP);
                                super.visitVarInsn(Opcodes.ALOAD, 3);
                                super.visitVarInsn(Opcodes.ALOAD, 2);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                    "loadRctTrainersParallel", "(Ljava/lang/Object;Ljava/util/Map;Ljava/util/Map;)V", false);
                                return;
                            }
                            super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchShowdownCheckAccess(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("checkAccess".equals(name)
                        && "(Ljava/nio/file/Path;Ljava/util/Set;[Ljava/nio/file/LinkOption;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitFieldInsn(Opcodes.GETFIELD,
                                "com/cobblemon/mod/common/battles/runner/graal/GraalShowdownService$createContext$1",
                                "$wd", "Ljava/nio/file/Path;");
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "checkShowdownAccess", "(Ljava/nio/file/Path;Ljava/nio/file/Path;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(2, 4);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchCobblemonJsonDataRegistry(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("reload".equals(name) && "(Lnet/minecraft/class_3300;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "reloadJsonDataRegistryParallel", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(2, 2);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchCobblemonDummyBattle(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("initialize$lambda$7".equals(name)
                        && "(Lcom/cobblemon/mod/common/battles/BagItems;)Lkotlin/Unit;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitFieldInsn(Opcodes.GETSTATIC, "kotlin/Unit", "INSTANCE", "Lkotlin/Unit;");
                            target.visitInsn(Opcodes.ARETURN);
                            target.visitMaxs(1, 1);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchRaidBossReloadImpl(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public void visitEnd() {
                MethodVisitor mv = super.visitMethod(Opcodes.ACC_PUBLIC, "load", "(Lnet/minecraft/class_3300;)V", null, null);
                mv.visitCode();
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                    "loadRaidBossesParallel", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                mv.visitInsn(Opcodes.RETURN);
                mv.visitMaxs(2, 2);
                mv.visitEnd();
                super.visitEnd();
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    // ==================== WAVE 2: WORLD-JOIN BYTECODE PATCHES ====================

    private static byte[] patchNetworkEncryptionUtils(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("method_15237".equals(name) && "()Ljava/security/KeyPair;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "takePreGeneratedKeyPair", "()Ljava/security/KeyPair;", false);
                            mv.visitInsn(Opcodes.DUP);
                            Label miss = new Label();
                            mv.visitJumpInsn(Opcodes.IFNULL, miss);
                            mv.visitInsn(Opcodes.ARETURN);
                            mv.visitLabel(miss);
                            mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[]{"java/security/KeyPair"});
                            mv.visitInsn(Opcodes.POP);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchCobblemonServerReloader(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public void visitEnd() {
                MethodVisitor mv = super.visitMethod(Opcodes.ACC_PUBLIC, "method_25931",
                    "(Lnet/minecraft/class_3302$class_4045;Lnet/minecraft/class_3300;Lnet/minecraft/class_3695;Lnet/minecraft/class_3695;Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
                    null, null);
                mv.visitCode();
                mv.visitVarInsn(Opcodes.ALOAD, 0); // this (reloader)
                mv.visitVarInsn(Opcodes.ALOAD, 1); // synchronizer
                mv.visitVarInsn(Opcodes.ALOAD, 2); // manager
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                    "overlapCobblemonServerReloader",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/concurrent/CompletableFuture;", false);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(3, 7);
                mv.visitEnd();
                super.visitEnd();
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchIrisTransformPatcher(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("transformInternal".equals(name)
                        && "(Ljava/lang/String;Ljava/util/Map;Lnet/irisshaders/iris/pipeline/transform/parameter/Parameters;)Ljava/util/Map;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            // Check persistent disk cache first
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitVarInsn(Opcodes.ALOAD, 2);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "irisTransformLookup", "(Ljava/lang/String;Ljava/util/Map;Ljava/lang/Object;)Ljava/util/Map;", false);
                            mv.visitInsn(Opcodes.DUP);
                            Label miss = new Label();
                            mv.visitJumpInsn(Opcodes.IFNULL, miss);
                            mv.visitInsn(Opcodes.ARETURN);
                            mv.visitLabel(miss);
                            mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[]{"java/util/Map"});
                            mv.visitInsn(Opcodes.POP);
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                // Stack has: [resultMap]
                                super.visitVarInsn(Opcodes.ASTORE, 4);
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitVarInsn(Opcodes.ALOAD, 2);
                                super.visitVarInsn(Opcodes.ALOAD, 4);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                    "irisTransformStore", "(Ljava/lang/String;Ljava/util/Map;Ljava/lang/Object;Ljava/util/Map;)V", false);
                                super.visitVarInsn(Opcodes.ALOAD, 4);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchIrisJcppProcessor(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("glslPreprocessSource".equals(name)
                        && "(Ljava/lang/String;Ljava/lang/Iterable;)Ljava/lang/String;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "jcppLookup", "(Ljava/lang/String;Ljava/lang/Iterable;)Ljava/lang/String;", false);
                            mv.visitInsn(Opcodes.DUP);
                            Label miss = new Label();
                            mv.visitJumpInsn(Opcodes.IFNULL, miss);
                            mv.visitInsn(Opcodes.ARETURN);
                            mv.visitLabel(miss);
                            mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[]{"java/lang/String"});
                            mv.visitInsn(Opcodes.POP);
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                    "jcppStoreRet", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Iterable;)Ljava/lang/String;", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchCobblemonSpawnPool(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("onServerLoad".equals(name) && "(Lnet/minecraft/server/MinecraftServer;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "parallelSpawnPoolServerLoad", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(2, 2);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchVanillaJsonDataLoader(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("method_51148".equals(name)
                        && "(Lnet/minecraft/class_3300;Ljava/lang/String;Lcom/google/gson/Gson;Ljava/util/Map;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitCode() {
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitVarInsn(Opcodes.ALOAD, 1);
                            target.visitVarInsn(Opcodes.ALOAD, 2);
                            target.visitVarInsn(Opcodes.ALOAD, 3);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                "loadJsonDataParallel", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;Ljava/util/Map;)V", false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(4, 4);
                            target.visitEnd();
                        }
                    };
                }
                return target;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static byte[] patchRctTrainerRegistry(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("init".equals(name) && "(Lnet/minecraft/server/MinecraftServer;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "boothooks/BootHooks",
                                    "kickOffRctConvertAsync", "(Ljava/lang/Object;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }
}
