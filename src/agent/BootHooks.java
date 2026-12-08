package boothooks;

import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

public final class BootHooks {
    private static volatile Map<String, Object> tokenTypeMap;

    public static Object tokenTypeBySymbol(String symbol, Object[] enumValues) {
        if (symbol == null) return null;
        Map<String, Object> map = tokenTypeMap;
        if (map == null) {
            synchronized (BootHooks.class) {
                map = tokenTypeMap;
                if (map == null) {
                    Map<String, Object> built = new HashMap<>(64);
                    try {
                        if (enumValues != null && enumValues.length > 0) {
                            Method getSymbol = enumValues[0].getClass().getMethod("getSymbol");
                            getSymbol.setAccessible(true);
                            for (Object v : enumValues) {
                                String sym = (String) getSymbol.invoke(v);
                                if (sym != null) {
                                    built.putIfAbsent(sym, v);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        System.err.println("[BootHooks] TokenType cache build error: " + t);
                    }
                    tokenTypeMap = map = built;
                }
            }
        }
        return map.get(symbol);
    }

    @SuppressWarnings("unchecked")
    public static void loadAnimationsParallel(Object resourceManager, List<String> directories,
                                              Object gson, Map<String, Object> animationGroups) {
        long t0 = System.nanoTime();
        try {
            ClassLoader cl = gson.getClass().getClassLoader();
            Class<?> jsonPoseCls = Class.forName("com.cobblemon.mod.common.client.render.models.blockbench.JsonPose", true, cl);
            Object companion = jsonPoseCls.getField("Companion").get(null);
            Class<?> factoryIface = Class.forName("com.cobblemon.mod.common.client.render.models.blockbench.AnimationReferenceFactory", true, cl);
            Class<?> bedrockFactoryCls = Class.forName("com.cobblemon.mod.common.client.render.models.blockbench.BedrockAnimationReferenceFactory", true, cl);
            Object bedrockFactory = bedrockFactoryCls.getField("INSTANCE").get(null);
            Method regMethod = companion.getClass().getMethod("registerAnimationFactory", String.class, factoryIface);
            regMethod.setAccessible(true);
            regMethod.invoke(companion, "bedrock", bedrockFactory);

            animationGroups.clear();

            Method listResources = resourceManager.getClass().getMethod("method_14488", String.class, Predicate.class);
            listResources.setAccessible(true);
            Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
            Method getPath = idCls.getMethod("method_12832");
            getPath.setAccessible(true);
            Predicate<Object> pred = id -> {
                try {
                    String path = (String) getPath.invoke(id);
                    return path != null && path.endsWith(".animation.json");
                } catch (Throwable t) {
                    return false;
                }
            };

            List<Map.Entry<Object, Object>> allEntries = new ArrayList<>(1500);
            for (String dir : directories) {
                Map<Object, Object> map = (Map<Object, Object>) listResources.invoke(resourceManager, dir, pred);
                if (map != null) {
                    allEntries.addAll(map.entrySet());
                }
            }

            Class<?> groupCls = Class.forName("com.cobblemon.mod.common.client.render.models.blockbench.bedrock.animation.BedrockAnimationGroup", true, cl);
            Method fromJson = gson.getClass().getMethod("fromJson", Reader.class, Class.class);
            fromJson.setAccessible(true);
            Method getAnimations = groupCls.getMethod("getAnimations");
            getAnimations.setAccessible(true);
            Class<?> animCls = Class.forName("com.cobblemon.mod.common.client.render.models.blockbench.bedrock.animation.BedrockAnimation", true, cl);
            Method setName = animCls.getMethod("setName", String.class);
            setName.setAccessible(true);
            Method checkForErrors = animCls.getMethod("checkForErrors");
            checkForErrors.setAccessible(true);
            Class<?> resCls = Class.forName("net.minecraft.class_3298", true, cl);
            Method openStream = resCls.getMethod("method_14482");
            openStream.setAccessible(true);

            int n = allEntries.size();
            // Stage 1: Fast sequential/low-contention read into byte[] (avoids ZipFile lock storms across 16 threads)
            byte[][] rawBytes = new byte[n][];
            String[] groupNames = new String[n];
            for (int i = 0; i < n; i++) {
                Map.Entry<Object, Object> entry = allEntries.get(i);
                try {
                    String path = (String) getPath.invoke(entry.getKey());
                    int slash = path.lastIndexOf('/');
                    String fileName = slash >= 0 ? path.substring(slash + 1) : path;
                    groupNames[i] = fileName.replace(".animation.json", "");
                    try (InputStream is = (InputStream) openStream.invoke(entry.getValue())) {
                        rawBytes[i] = is.readAllBytes();
                    }
                } catch (Throwable t) {
                    System.err.println("[BootHooks] Failed reading animation " + entry.getKey() + ": " + t);
                }
            }
            long tRead = System.nanoTime();

            // Stage 2: Pure CPU-bound parallel JSON + MoLang parsing (zero I/O lock contention)
            Object[] groups = new Object[n];
            int[] counts = new int[n];
            AtomicBoolean hadErrors = new AtomicBoolean(false);

            int threads = Math.min(12, Math.max(4, Runtime.getRuntime().availableProcessors()));
            ForkJoinPool pool = new ForkJoinPool(threads);
            try {
                pool.submit(() -> java.util.stream.IntStream.range(0, n).parallel().forEach(i -> {
                    byte[] data = rawBytes[i];
                    if (data == null) return;
                    try (Reader reader = new InputStreamReader(new ByteArrayInputStream(data), StandardCharsets.UTF_8)) {
                        Object group = fromJson.invoke(gson, reader, groupCls);
                        if (group == null) return;
                        Map<String, Object> anims = (Map<String, Object>) getAnimations.invoke(group);
                        for (Map.Entry<String, Object> ae : anims.entrySet()) {
                            Object anim = ae.getValue();
                            setName.invoke(anim, ae.getKey());
                            try {
                                checkForErrors.invoke(anim);
                            } catch (InvocationTargetException ite) {
                                hadErrors.set(true);
                                System.err.println("[BootHooks] Animation error in " + ae.getKey() + ": " + ite.getCause());
                            }
                        }
                        groups[i] = group;
                        counts[i] = anims.size();
                    } catch (Throwable t) {
                        System.err.println("[BootHooks] Failed parsing animation " + groupNames[i] + ": " + t);
                    }
                })).get();
            } finally {
                pool.shutdown();
            }

            int totalAnims = 0;
            for (int i = 0; i < n; i++) {
                if (groupNames[i] != null && groups[i] != null) {
                    animationGroups.put(groupNames[i], groups[i]);
                    totalAnims += counts[i];
                }
            }

            long readMs = (tRead - t0) / 1_000_000L;
            long parseMs = (System.nanoTime() - tRead) / 1_000_000L;
            System.out.println("[BootAgent] Parallel loaded " + totalAnims + " animations from " + animationGroups.size()
                + " groups in " + (readMs + parseMs) + "ms (read=" + readMs + "ms, parse=" + parseMs + "ms, " + threads + " threads)");
        } catch (Throwable t) {
            System.err.println("[BootHooks] loadAnimationsParallel fatal error: " + t);
            t.printStackTrace();
        }
    }

    /**
     * Thread-safe queue() for async ShowdownThread.
     */
    @SuppressWarnings("unchecked")
    public static void showdownQueue(Object action, CountDownLatch latch, Queue<Object> whenReady) {
        if (action == null) return;
        boolean runNow;
        synchronized (whenReady) {
            runNow = (latch.getCount() == 0);
            if (!runNow) {
                whenReady.add(action);
            }
        }
        if (runNow) {
            invokeShowdownAction(action);
        }
    }

    private static final Object SHOWDOWN_LOCK = new Object();
    private static volatile boolean showdownPreWarmed = false;

    /**
     * Called at the end of ShowdownThread.run() after latch.countDown() to drain queued actions asynchronously,
     * then pre-warm GraalJS Showdown bundle in background during game boot (saves ~1.3-1.6s on world join!).
     */
    public static void showdownDrainReady(Queue<Object> whenReady) {
        List<Object> toRun;
        synchronized (whenReady) {
            toRun = whenReady.isEmpty() ? Collections.emptyList() : new ArrayList<>(whenReady);
            whenReady.clear();
        }
        synchronized (SHOWDOWN_LOCK) {
            for (Object action : toRun) {
                invokeShowdownAction(action);
            }
            if (!showdownPreWarmed) {
                showdownPreWarmed = true;
                preWarmShowdown();
            }
        }
    }

    private static void preWarmShowdown() {
        long t0 = System.nanoTime();
        try {
            ClassLoader cl = BootHooks.class.getClassLoader();
            Class<?> svcCls = Class.forName("com.cobblemon.mod.common.battles.runner.ShowdownService", true, cl);
            Object companion = svcCls.getField("Companion").get(null);
            Object service = companion.getClass().getMethod("getService").invoke(companion);
            if (service == null) return;
            // Warm up GraalJS Showdown bundle (typechart, moves, abilities, items) during idle boot time
            try {
                Method getCtx = service.getClass().getMethod("getContext");
                Object ctx = getCtx.invoke(service);
                if (ctx != null) {
                    Method eval = ctx.getClass().getMethod("eval", String.class, CharSequence.class);
                    eval.invoke(ctx, "js", "require('./data/typechart');");
                }
            } catch (Throwable ignored) {}
            try {
                Method getRegData = service.getClass().getMethod("getRegistryData", String.class);
                getRegData.invoke(service, "move");
                getRegData.invoke(service, "ability");
                getRegData.invoke(service, "item");
            } catch (Throwable ignored) {}
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[BootHooks] Pre-warmed GraalJS Showdown in background during boot in " + ms + "ms");
        } catch (Throwable t) {
            System.err.println("[BootHooks] preWarmShowdown error: " + t);
        }
    }

    private static void invokeShowdownAction(Object action) {
        synchronized (SHOWDOWN_LOCK) {
            try {
                ClassLoader cl = action.getClass().getClassLoader();
                Class<?> svcCls = Class.forName("com.cobblemon.mod.common.battles.runner.ShowdownService", true, cl);
                Object companion = svcCls.getField("Companion").get(null);
                Method getService = companion.getClass().getMethod("getService");
                getService.setAccessible(true);
                Object service = getService.invoke(companion);
                Method invoke = action.getClass().getMethod("invoke", Object.class);
                invoke.setAccessible(true);
                invoke.invoke(action, service);
            } catch (Throwable t) {
                System.err.println("[BootHooks] showdown action error: " + t);
            }
        }
    }

    /**
     * Parallel replacement for VaryingModelRepository.reload(ResourceManager).
     * Runs registerModels, registerPosers, and registerVariations concurrently (all 3 write to disjoint maps).
     */
    @SuppressWarnings("unchecked")
    public static void reloadVaryingModelsParallel(Object repoInstance, Object resourceManager) {
        long t0 = System.nanoTime();
        try {
            Class<?> cls = repoInstance.getClass();
            Field varField = cls.getDeclaredField("variations");
            varField.setAccessible(true);
            ((Map<?, ?>) varField.get(null)).clear();
            Field posField = cls.getDeclaredField("posers");
            posField.setAccessible(true);
            ((Map<?, ?>) posField.get(null)).clear();

            Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cls.getClassLoader());
            Method regModels = cls.getMethod("registerModels", rmCls);
            Method regPosers = cls.getMethod("registerPosers", rmCls);
            Method regVars = cls.getMethod("registerVariations", rmCls);
            regModels.setAccessible(true);
            regPosers.setAccessible(true);
            regVars.setAccessible(true);

            CompletableFuture<Void> f1 = CompletableFuture.runAsync(() -> {
                try { regModels.invoke(repoInstance, resourceManager); } catch (Throwable t) { t.printStackTrace(); }
            });
            try { regPosers.invoke(repoInstance, resourceManager); } catch (Throwable t) { t.printStackTrace(); }
            f1.get();
            // registerVariations depends on models + posers already being populated
            try { regVars.invoke(repoInstance, resourceManager); } catch (Throwable t) { t.printStackTrace(); }

            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[BootAgent] Parallel reloaded VaryingModelRepository in " + ms + "ms");
        } catch (Throwable t) {
            System.err.println("[BootHooks] reloadVaryingModelsParallel error: " + t);
            t.printStackTrace();
        }
    }

    private static volatile Field cullReadyField = null;
    private static volatile Method initShapeMethod = null;
    private static volatile boolean moreCullingFirstReloadDone = false;

    public static void ensureMoreCullingShape(Object state) {
        synchronized (state) {
            try {
                Field f = cullReadyField;
                Method m = initShapeMethod;
                if (f == null || m == null) {
                    f = state.getClass().getField("bootagent$cullReady");
                    m = state.getClass().getMethod("moreculling$initShapeCache");
                    m.setAccessible(true);
                    cullReadyField = f;
                    initShapeMethod = m;
                }
                if (!f.getBoolean(state)) {
                    m.invoke(state);
                    f.setBoolean(state, true);
                }
            } catch (Throwable t) {
                System.err.println("[BootHooks] ensureMoreCullingShape error: " + t);
            }
        }
    }

    public static void moreCullingResetShapes() {
        if (!moreCullingFirstReloadDone) {
            moreCullingFirstReloadDone = true;
            System.out.println("[BootAgent] Deferred MoreCulling shape cache init (lazy on-demand)");
            try {
                Class<?> ba = ClassLoader.getSystemClassLoader().loadClass("bootagent.BootAgent");
                ba.getMethod("saveMixinCacheNow").invoke(null);
            } catch (Throwable ignored) {}
            if ("true".equals(System.getProperty("bootagent.testNewWorld"))) {
                startAutoNewWorldTest();
            } else if (System.getProperty("bootagent.testExistingWorld") != null
                    && !System.getProperty("bootagent.testExistingWorld").isEmpty()) {
                startAutoExistingWorldTest(System.getProperty("bootagent.testExistingWorld"));
            }
            return;
        }
        try {
            ClassLoader cl = BootHooks.class.getClassLoader();
            Class<?> blockCls = Class.forName("net.minecraft.class_2248", true, cl);
            Iterable<?> states = (Iterable<?>) blockCls.getField("field_10651").get(null);
            Field f = cullReadyField;
            for (Object st : states) {
                if (f == null) {
                    f = st.getClass().getField("bootagent$cullReady");
                    cullReadyField = f;
                }
                f.setBoolean(st, false);
            }
        } catch (Throwable t) {
            System.err.println("[BootHooks] moreCullingResetShapes error: " + t);
        }
    }

    // === Wave 6: Lazy Render-thread Iris shaderpack loading ===
    private static volatile boolean irisShaderpackDeferred = false;
    private static volatile boolean irisShaderpackLoaded = false;

    public static void irisDeferShaderpack() {
        irisShaderpackDeferred = true;
        System.out.println("[BootAgent] Deferred Iris.loadShaderpack() until world join / ShaderPackScreen");
    }

    public static void irisMarkShaderpackLoaded() {
        irisShaderpackLoaded = true;
    }

    public static void irisEnsureShaderpackLoaded() {
        if (!irisShaderpackDeferred || irisShaderpackLoaded) return;
        irisShaderpackLoaded = true;
        long t0 = System.nanoTime();
        try {
            ClassLoader cl = BootHooks.class.getClassLoader();
            Class<?> irisCls = Class.forName("net.irisshaders.iris.Iris", true, cl);
            Method m = irisCls.getMethod("loadShaderpack");
            m.setAccessible(true);
            m.invoke(null);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[BootAgent] Lazy loaded Iris shaderpack on Render thread in " + ms + "ms");
        } catch (Throwable t) {
            System.err.println("[BootHooks] irisEnsureShaderpackLoaded error: " + t);
            t.printStackTrace();
        }
    }

    // === Wave 3: Overlap Cobblemon reloadCodedAssets with ResourceManager prepare phase ===
    @SuppressWarnings("unchecked")
    public static CompletableFuture<Void> cobblemonReloadAsync(
            Object synchronizer, Object manager, Object prepareProfiler, Object applyProfiler,
            Executor prepareExecutor, Executor applyExecutor) {
        try {
            ClassLoader cl = BootHooks.class.getClassLoader();
            Class<?> cobClientCls = Class.forName("com.cobblemon.mod.common.client.CobblemonClient", true, cl);
            Object cobClientInst = cobClientCls.getField("INSTANCE").get(null);
            Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cl);
            Method reloadCoded = cobClientCls.getMethod("reloadCodedAssets", rmCls);
            reloadCoded.setAccessible(true);

            // Start reloadCodedAssets immediately on a dedicated background thread (overlaps with all atlases/sounds/fonts/EMF!)
            CompletableFuture<Void> codedFuture = CompletableFuture.runAsync(() -> {
                long t0 = System.nanoTime();
                try {
                    reloadCoded.invoke(cobClientInst, manager);
                    long ms = (System.nanoTime() - t0) / 1_000_000L;
                    System.out.println("[BootAgent] Overlapped Cobblemon reloadCodedAssets finished in " + ms + "ms (background)");
                } catch (Throwable t) {
                    System.err.println("[BootHooks] cobblemonReloadAsync codedAssets error: " + t);
                    t.printStackTrace();
                }
            });

            // Reload all CobblemonAtlases normally
            Class<?> atlasesCls = Class.forName("com.cobblemon.mod.common.client.render.atlas.CobblemonAtlases", true, cl);
            Object atlasesInst = atlasesCls.getField("INSTANCE").get(null);
            Method getAtlases = atlasesCls.getMethod("getAtlases");
            Set<?> atlases = (Set<?>) getAtlases.invoke(atlasesInst);

            Class<?> syncCls = Class.forName("net.minecraft.class_3302$class_4045", true, cl);
            Class<?> profCls = Class.forName("net.minecraft.class_3695", true, cl);
            Class<?> holderCls = Class.forName("net.minecraft.class_4075", true, cl);
            Method atlasReload = holderCls.getMethod("method_25931", syncCls, rmCls, profCls, profCls, Executor.class, Executor.class);
            atlasReload.setAccessible(true);

            List<CompletableFuture<?>> futures = new ArrayList<>(atlases.size() + 1);
            futures.add(codedFuture);
            for (Object atlas : atlases) {
                CompletableFuture<?> af = (CompletableFuture<?>) atlasReload.invoke(
                    atlas, synchronizer, manager, prepareProfiler, applyProfiler, prepareExecutor, applyExecutor
                );
                futures.add(af);
            }
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        } catch (Throwable t) {
            System.err.println("[BootHooks] cobblemonReloadAsync error: " + t);
            t.printStackTrace();
            return CompletableFuture.completedFuture(null);
        }
    }

    // === Wave 3: Async ResourcefulLib HighlightHandler.apply ===
    private static final ThreadLocal<Boolean> inHighlightAsync = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static boolean tryOffloadHighlightApply(Object handler, Map<?, ?> map, Object rm, Object profiler) {
        if (Boolean.TRUE.equals(inHighlightAsync.get())) {
            return false; // already inside background task, run real body
        }
        CompletableFuture.runAsync(() -> {
            inHighlightAsync.set(Boolean.TRUE);
            try {
                ClassLoader cl = handler.getClass().getClassLoader();
                Class<?> hhCls = Class.forName("com.teamresourceful.resourcefullib.client.highlights.HighlightHandler", true, cl);
                Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cl);
                Class<?> profCls = Class.forName("net.minecraft.class_3695", true, cl);
                Method m = hhCls.getDeclaredMethod("apply", Map.class, rmCls, profCls);
                m.setAccessible(true);
                m.invoke(handler, map, rm, profiler);
            } catch (Throwable t) {
                System.err.println("[BootHooks] tryOffloadHighlightApply error: " + t);
            } finally {
                inHighlightAsync.set(Boolean.FALSE);
            }
        });
        return true;
    }

    // === Wave 8: Sequential background offload for EMFManager.setupAnimationsFromJemToModel ===
    private static final ExecutorService emfBgExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BootAgent-EMFAnim");
        t.setDaemon(true);
        return t;
    });
    private static final ThreadLocal<Boolean> inEmfAsync = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static volatile Method emfSetupAnimMethod = null;

    public static boolean tryOffloadEmfAnimations(Object manager, Object jemData, Object modelRoot, int variantNum) {
        if (Boolean.TRUE.equals(inEmfAsync.get())) {
            return false;
        }
        emfBgExecutor.execute(() -> {
            inEmfAsync.set(Boolean.TRUE);
            try {
                Method m = emfSetupAnimMethod;
                if (m == null) {
                    ClassLoader cl = manager.getClass().getClassLoader();
                    Class<?> jemCls = Class.forName("traben.entity_model_features.models.jem_objects.EMFJemData", true, cl);
                    Class<?> rootCls = Class.forName("traben.entity_model_features.models.parts.EMFModelPartRoot", true, cl);
                    m = manager.getClass().getMethod("setupAnimationsFromJemToModel", jemCls, rootCls, int.class);
                    m.setAccessible(true);
                    emfSetupAnimMethod = m;
                }
                m.invoke(manager, jemData, modelRoot, variantNum);
            } catch (Throwable t) {
                System.err.println("[BootHooks] tryOffloadEmfAnimations error: " + t);
            } finally {
                inEmfAsync.set(Boolean.FALSE);
            }
        });
        return true;
    }

    // === Wave 10: Sequential background offload for AutoConfig JanksonConfigSerializer.serialize ===
    private static final ExecutorService configSaveExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BootAgent-ConfigSave");
        t.setDaemon(true);
        return t;
    });
    private static final ThreadLocal<Boolean> inConfigSaveAsync = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static volatile Method janksonSerializeMethod = null;

    public static boolean tryOffloadJanksonSerialize(Object serializer, Object configData) {
        if (Boolean.TRUE.equals(inConfigSaveAsync.get())) {
            return false;
        }
        configSaveExecutor.execute(() -> {
            inConfigSaveAsync.set(Boolean.TRUE);
            try {
                Method m = janksonSerializeMethod;
                if (m == null) {
                    ClassLoader cl = serializer.getClass().getClassLoader();
                    Class<?> cfgCls = Class.forName("me.shedaniel.autoconfig.ConfigData", true, cl);
                    m = serializer.getClass().getMethod("serialize", cfgCls);
                    m.setAccessible(true);
                    janksonSerializeMethod = m;
                }
                m.invoke(serializer, configData);
            } catch (Throwable t) {
                System.err.println("[BootHooks] tryOffloadJanksonSerialize error: " + t);
            } finally {
                inConfigSaveAsync.set(Boolean.FALSE);
            }
        });
        return true;
    }

    private static void startAutoNewWorldTest() {
        Thread t = new Thread(() -> {
            try {
                // Wait until TitleScreen is fully up and ModernFix has printed "Game took"
                Thread.sleep(3000L);
                ClassLoader cl = BootHooks.class.getClassLoader();
                Class<?> mcCls = Class.forName("net.minecraft.class_310", true, cl);
                Class<?> screenCls = Class.forName("net.minecraft.class_437", true, cl);
                Class<?> createCls = Class.forName("net.minecraft.class_525", true, cl);
                Object client = mcCls.getMethod("method_1551").invoke(null);
                Field curScreenF = mcCls.getField("field_1755");
                Method executeM = mcCls.getMethod("execute", Runnable.class);
                Method openCreateM = createCls.getMethod("method_31130", mcCls, screenCls);
                Method createLevelM = createCls.getDeclaredMethod("method_2736");
                createLevelM.setAccessible(true);

                final long[] tOpenStart = {0L};
                executeM.invoke(client, (Runnable) () -> {
                    try {
                        tOpenStart[0] = System.nanoTime();
                        System.out.println("[BootTest] Opening CreateWorldScreen...");
                        Object cur = curScreenF.get(client);
                        openCreateM.invoke(null, client, cur);
                    } catch (Throwable ex) {
                        System.err.println("[BootTest] openCreate error: " + ex);
                        ex.printStackTrace();
                    }
                });

                // Poll until currentScreen becomes CreateWorldScreen (class_525)
                for (int i = 0; i < 200; i++) {
                    Thread.sleep(100L);
                    Object cur = curScreenF.get(client);
                    if (cur != null && createCls.isInstance(cur)) {
                        long openMs = (System.nanoTime() - tOpenStart[0]) / 1_000_000L;
                        System.out.println("[BootTest] CreateWorldScreen opened in " + openMs + "ms");
                        final Object cws = cur;
                        executeM.invoke(client, (Runnable) () -> {
                            try {
                                System.out.println("[BootTest] Triggering CreateWorldScreen.createLevel()...");
                                createLevelM.invoke(cws);
                            } catch (Throwable ex) {
                                System.err.println("[BootTest] createLevel error: " + ex);
                                ex.printStackTrace();
                            }
                        });
                        return;
                    }
                }
                System.err.println("[BootTest] Timed out waiting for CreateWorldScreen!");
            } catch (Throwable ex) {
                System.err.println("[BootTest] startAutoNewWorldTest error: " + ex);
                ex.printStackTrace();
            }
        }, "BootTest-NewWorld");
        t.setDaemon(true);
        t.start();
    }

    private static void startAutoExistingWorldTest(final String worldName) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2500L);
                ClassLoader cl = BootHooks.class.getClassLoader();
                Class<?> mcCls = Class.forName("net.minecraft.class_310", true, cl);
                Class<?> loaderCls = Class.forName("net.minecraft.class_7196", true, cl);
                Object client = mcCls.getMethod("method_1551").invoke(null);
                Method executeM = mcCls.getMethod("execute", Runnable.class);
                Method getLoaderM = mcCls.getMethod("method_41735");
                Method openWorldM = loaderCls.getMethod("method_57784", String.class, Runnable.class);

                if ("true".equals(System.getProperty("bootagent.profileWorldJoin"))) {
                    startWorldJoinSampler();
                }

                executeM.invoke(client, (Runnable) () -> {
                    try {
                        System.out.println("[BootTest] Opening existing world: " + worldName);
                        Object loader = getLoaderM.invoke(client);
                        openWorldM.invoke(loader, worldName, (Runnable) () -> {});
                    } catch (Throwable ex) {
                        System.err.println("[BootTest] openExistingWorld error: " + ex);
                        ex.printStackTrace();
                    }
                });
            } catch (Throwable ex) {
                System.err.println("[BootTest] startAutoExistingWorldTest error: " + ex);
                ex.printStackTrace();
            }
        }, "BootTest-ExistingWorld");
        t.setDaemon(true);
        t.start();
    }

    private static void startWorldJoinSampler() {
        Thread s = new Thread(() -> {
            long t0 = System.nanoTime();
            Map<String, Integer> renderFrames = new HashMap<>();
            Map<String, Integer> serverFrames = new HashMap<>();
            List<String> timeline = new ArrayList<>();
            int samples = 0;
            try {
                for (int i = 0; i < 600; i++) {
                    Thread.sleep(50L);
                    Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
                    String rFrame = null, sFrame = null;
                    for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
                        String tn = e.getKey().getName();
                        StackTraceElement[] st = e.getValue();
                        if (st == null || st.length == 0) continue;
                        if ("Render thread".equals(tn)) {
                            rFrame = pickInteresting(st);
                            renderFrames.merge(rFrame, 1, Integer::sum);
                        } else if ("Server thread".equals(tn)) {
                            sFrame = pickInteresting(st);
                            serverFrames.merge(sFrame, 1, Integer::sum);
                        }
                    }
                    samples++;
                    if (i % 6 == 0) {
                        long ms = (System.nanoTime() - t0) / 1_000_000L;
                        timeline.add(String.format("+%05dms | R: %-58s | S: %s", ms,
                            rFrame != null ? rFrame : "-", sFrame != null ? sFrame : "-"));
                    }
                    if (i > 0 && i % 40 == 0) {
                        writeWorldProfile(samples, renderFrames, serverFrames, timeline);
                    }
                }
            } catch (InterruptedException ignored) {}
            writeWorldProfile(samples, renderFrames, serverFrames, timeline);
        }, "BootTest-WorldSampler");
        s.setDaemon(true);
        s.start();
    }

    private static String pickInteresting(StackTraceElement[] st) {
        String top = st[0].getClassName() + "." + st[0].getMethodName();
        for (StackTraceElement e : st) {
            String cn = e.getClassName();
            if (!cn.startsWith("java.") && !cn.startsWith("jdk.") && !cn.startsWith("sun.") && !cn.startsWith("com.sun.")) {
                return cn + "." + e.getMethodName() + ":" + e.getLineNumber();
            }
        }
        return top;
    }

    private static void writeWorldProfile(int samples, Map<String, Integer> rMap, Map<String, Integer> sMap, List<String> tl) {
        try {
            java.nio.file.Path out = java.nio.file.Paths.get("logs", "world_join_profile.txt");
            try (java.io.PrintWriter pw = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(out))) {
                pw.println("World-Join samples (50ms each): " + samples);
                pw.println("\n=== TIMELINE (300ms intervals) ===");
                for (String line : tl) pw.println(line);
                pw.println("\n=== TOP RENDER THREAD FRAMES ===");
                rMap.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue(), a.getValue())).limit(30)
                    .forEach(e -> pw.printf("%5.2fs (%3d) %s%n", e.getValue() * 0.05, e.getValue(), e.getKey()));
                pw.println("\n=== TOP SERVER THREAD FRAMES ===");
                sMap.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue(), a.getValue())).limit(30)
                    .forEach(e -> pw.printf("%5.2fs (%3d) %s%n", e.getValue() * 0.05, e.getValue(), e.getKey()));
            }
        } catch (Throwable ignored) {}
    }

    // ==================== WAVE 1 & 2: EXISTING-WORLD JOIN OPTIMIZATIONS ====================

    private static volatile CompletableFuture<java.security.KeyPair> preGenKeyPairFuture = startPreGenKeyPair();

    private static CompletableFuture<java.security.KeyPair> startPreGenKeyPair() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                java.security.KeyPairGenerator gen = java.security.KeyPairGenerator.getInstance("RSA");
                gen.initialize(1024);
                return gen.generateKeyPair();
            } catch (Throwable t) {
                return null;
            }
        });
    }

    public static java.security.KeyPair takePreGeneratedKeyPair() {
        CompletableFuture<java.security.KeyPair> f = preGenKeyPairFuture;
        if (f != null) {
            preGenKeyPairFuture = startPreGenKeyPair();
            try {
                return f.get();
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static final ConcurrentHashMap<java.nio.file.Path, java.nio.file.Path> realWdCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<java.nio.file.Path, Set<java.nio.file.Path>> wdFileIndex = new ConcurrentHashMap<>();

    public static void checkShowdownAccess(java.nio.file.Path wd, java.nio.file.Path path) throws IOException {
        java.nio.file.Path realWd = realWdCache.computeIfAbsent(wd, k -> {
            try {
                return k.toRealPath(java.nio.file.LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                return k.toAbsolutePath().normalize();
            }
        });
        Set<java.nio.file.Path> files = wdFileIndex.computeIfAbsent(realWd, root -> {
            Set<java.nio.file.Path> set = ConcurrentHashMap.newKeySet(512);
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(root)) {
                walk.forEach(p -> set.add(p.toAbsolutePath().normalize()));
            } catch (IOException ignored) {}
            return set;
        });
        java.nio.file.Path norm = path.toAbsolutePath().normalize();
        if (!norm.startsWith(realWd)) {
            throw new IOException("Someone has put hacked JS files into datapacks because file access is being attempted outside of controlled folders.");
        }
        if (files.contains(norm)) return;
        // Fallback once in case a file was newly written to showdown dir at runtime
        if (java.nio.file.Files.exists(norm, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            files.add(norm);
            return;
        }
        throw new java.nio.file.NoSuchFileException(path.toString());
    }

    // Plain Object[] {trainerManager, resourceManager, ids, loaded, converted, parseMs} — avoids inner class in KnotClassLoader
    private static volatile CompletableFuture<Object[]> rctPrefetchFuture = null;
    private static volatile Object rctPrefetchManagerRef = null;
    private static volatile Object rctPrefetchRmRef = null;

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void prefetchRctTrainersAsync(Object trainerManager, Object resourceManager) {
        if (trainerManager == null || resourceManager == null) return;
        rctPrefetchManagerRef = trainerManager;
        rctPrefetchRmRef = resourceManager;
        rctPrefetchFuture = CompletableFuture.supplyAsync(() -> {
            long t0 = System.nanoTime();
            try {
                Class<?> tmCls = trainerManager.getClass();
                ClassLoader cl = tmCls.getClassLoader();
                Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cl);
                Class<?> dpMgrCls = Class.forName("com.gitlab.srcmc.rctmod.api.data.pack.DataPackManager", true, cl);
                Method reloadMethod = dpMgrCls.getDeclaredMethod("reload", rmCls);
                reloadMethod.setAccessible(true);
                reloadMethod.invoke(trainerManager, resourceManager);

                Class<?> resOutIface = Class.forName("net.minecraft.class_3262$class_7664", true, cl);
                Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
                Method getPath = idCls.getMethod("method_12832");
                getPath.setAccessible(true);
                Class<?> pathUtilsCls = Class.forName("com.gitlab.srcmc.rctmod.api.utils.PathUtils", true, cl);
                Method filenameMethod = pathUtilsCls.getMethod("filename", String.class);
                filenameMethod.setAccessible(true);
                Class<?> mobDataCls = Class.forName("com.gitlab.srcmc.rctmod.api.data.pack.TrainerMobData", true, cl);

                Method listTrainerTeams = tmCls.getMethod("listTrainerTeams", resOutIface);
                listTrainerTeams.setAccessible(true);
                Method loadResource = tmCls.getMethod("loadResource", String.class, String.class, java.util.function.Consumer.class, Class.class);
                loadResource.setAccessible(true);

                List<String> ids = new ArrayList<>(2048);
                Object collector = Proxy.newProxyInstance(cl, new Class<?>[]{resOutIface}, (proxy, method, args) -> {
                    if (args != null && args.length >= 1 && args[0] != null) {
                        String p = (String) getPath.invoke(args[0]);
                        String fn = (String) filenameMethod.invoke(null, p);
                        ids.add(fn);
                    }
                    return null;
                });
                listTrainerTeams.invoke(trainerManager, collector);

                int n = ids.size();
                if (n == 0) return new Object[]{trainerManager, resourceManager, ids, new ConcurrentHashMap<>(), null, Long.valueOf(0L)};

                Object tmc = null;
                Method getTrainerTeam = mobDataCls.getMethod("getTrainerTeam");
                getTrainerTeam.setAccessible(true);
                Method rctErrorsCreate = null, tmcToTarget = null;
                try {
                    Class<?> modCommonCls = Class.forName("com.gitlab.srcmc.rctmod.ModCommon", true, cl);
                    Object rctApi = modCommonCls.getField("RCT").get(null);
                    Object rctRegistry = rctApi.getClass().getMethod("getTrainerRegistry").invoke(rctApi);
                    Field tmcField = rctRegistry.getClass().getDeclaredField("tmc");
                    tmcField.setAccessible(true);
                    tmc = tmcField.get(rctRegistry);
                    Class<?> rctErrorsCls = Class.forName("com.gitlab.srcmc.rctapi.api.errors.RCTErrors", true, cl);
                    rctErrorsCreate = rctErrorsCls.getMethod("create");
                    rctErrorsCreate.setAccessible(true);
                    Class<?> trainerModelCls = Class.forName("com.gitlab.srcmc.rctapi.api.models.TrainerModel", true, cl);
                    tmcToTarget = tmc.getClass().getMethod("toTarget", trainerModelCls, rctErrorsCls);
                    tmcToTarget.setAccessible(true);
                } catch (Throwable ignored) {
                    tmc = null;
                }
                final Object fTmc = tmc;
                final Method fRctErrorsCreate = rctErrorsCreate;
                final Method fTmcToTarget = tmcToTarget;

                ConcurrentHashMap<String, Object> loaded = new ConcurrentHashMap<>(n * 2);
                ConcurrentHashMap<String, Object[]> converted = (fTmc != null) ? new ConcurrentHashMap<>(n * 2) : null;
                int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
                ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                    Thread t = new Thread(r, "BootHooks-RCT-Prefetch");
                    t.setDaemon(true);
                    return t;
                });
                try {
                    List<Future<?>> futures = new ArrayList<>(threads);
                    int chunk = (n + threads - 1) / threads;
                    for (int t = 0; t < threads; t++) {
                        final int start = t * chunk;
                        final int end = Math.min(n, start + chunk);
                        if (start >= end) break;
                        futures.add(pool.submit(() -> {
                            for (int i = start; i < end; i++) {
                                String id = ids.get(i);
                                try {
                                    java.util.function.Consumer<Object> c = mob -> {
                                        if (mob != null) {
                                            loaded.put(id, mob);
                                            if (fTmc != null) {
                                                try {
                                                    Object team = getTrainerTeam.invoke(mob);
                                                    Object errs = fRctErrorsCreate.invoke(null);
                                                    Object npc = fTmcToTarget.invoke(fTmc, team, errs);
                                                    converted.put(id, new Object[]{npc, errs});
                                                } catch (Throwable ignored) {}
                                            }
                                        }
                                    };
                                    loadResource.invoke(trainerManager, id, "mobs", c, mobDataCls);
                                } catch (Throwable ignored) {}
                            }
                        }));
                    }
                    for (Future<?> f : futures) {
                        try { f.get(); } catch (Throwable ignored) {}
                    }
                } finally {
                    pool.shutdownNow();
                }
                long parseMs = (System.nanoTime() - t0) / 1_000_000L;
                System.out.println("[BootHooks] RCTmod background prefetch finished " + loaded.size() + " trainers in " + parseMs + "ms");
                return new Object[]{trainerManager, resourceManager, ids, loaded, converted, Long.valueOf(parseMs)};
            } catch (Throwable t) {
                System.err.println("[BootHooks] RCTmod background prefetch failed: " + t);
                return null;
            }
        });
    }

    public static boolean shouldSkipRctReload(Object trainerManager, Object resourceManager) {
        return rctPrefetchFuture != null && rctPrefetchManagerRef == trainerManager && rctPrefetchRmRef == resourceManager;
    }

    public static void reloadRctIfNeeded(Object trainerManager, Object resourceManager) {
        if (shouldSkipRctReload(trainerManager, resourceManager)) return;
        try {
            ClassLoader cl = trainerManager.getClass().getClassLoader();
            Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cl);
            Class<?> dpMgrCls = Class.forName("com.gitlab.srcmc.rctmod.api.data.pack.DataPackManager", true, cl);
            Method m = dpMgrCls.getDeclaredMethod("reload", rmCls);
            m.setAccessible(true);
            m.invoke(trainerManager, resourceManager);
        } catch (Throwable t) {
            System.err.println("[BootHooks] reloadRctIfNeeded error: " + t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void loadRctTrainersParallel(Object trainerManager, Map trainerMobs, Map existingTrainers) {
        long t0 = System.nanoTime();
        try {
            Class<?> tmCls = trainerManager.getClass();
            ClassLoader cl = tmCls.getClassLoader();
            Class<?> mobDataCls = Class.forName("com.gitlab.srcmc.rctmod.api.data.pack.TrainerMobData", true, cl);
            Method registerTrainer = tmCls.getDeclaredMethod("registerTrainer", String.class, mobDataCls, Map.class);
            registerTrainer.setAccessible(true);

            // Check if background prefetch already completed (or is finishing) for this TrainerManager!
            Object[] prefetched = null;
            CompletableFuture<Object[]> pf = rctPrefetchFuture;
            if (pf != null && rctPrefetchManagerRef == trainerManager) {
                rctPrefetchFuture = null;
                rctPrefetchManagerRef = null;
                rctPrefetchRmRef = null;
                try {
                    prefetched = pf.get();
                } catch (Throwable ignored) {}
            }

            Object rctRegistry = null;
            Method rctErrorsCheck = null, registerNpcObj = null, getEntity = null, setEntity = null;
            try {
                Class<?> modCommonCls = Class.forName("com.gitlab.srcmc.rctmod.ModCommon", true, cl);
                Object rctApi = modCommonCls.getField("RCT").get(null);
                rctRegistry = rctApi.getClass().getMethod("getTrainerRegistry").invoke(rctApi);
                Class<?> rctErrorsCls = Class.forName("com.gitlab.srcmc.rctapi.api.errors.RCTErrors", true, cl);
                rctErrorsCheck = rctErrorsCls.getMethod("check");
                rctErrorsCheck.setAccessible(true);
                Class<?> trainerNpcCls = Class.forName("com.gitlab.srcmc.rctapi.api.trainer.TrainerNPC", true, cl);
                Class<?> trainerIface = Class.forName("com.gitlab.srcmc.rctapi.api.trainer.Trainer", true, cl);
                registerNpcObj = rctRegistry.getClass().getMethod("registerNPC", String.class, trainerNpcCls);
                registerNpcObj.setAccessible(true);
                getEntity = trainerIface.getMethod("getEntity");
                getEntity.setAccessible(true);
                Class<?> livingCls = Class.forName("net.minecraft.class_1309", true, cl);
                setEntity = trainerNpcCls.getMethod("setEntity", livingCls);
                setEntity.setAccessible(true);
            } catch (Throwable ignored) {}

            if (prefetched != null && prefetched[2] != null) {
                List<String> pIds = (List<String>) prefetched[2];
                ConcurrentHashMap<String, Object> pLoaded = (ConcurrentHashMap<String, Object>) prefetched[3];
                ConcurrentHashMap<String, Object[]> pConv = (ConcurrentHashMap<String, Object[]>) prefetched[4];
                if ((pConv == null || pConv.isEmpty()) && rctRegistry != null && !pLoaded.isEmpty()) {
                    try {
                        Field tmcField = rctRegistry.getClass().getDeclaredField("tmc");
                        tmcField.setAccessible(true);
                        Object tmcObj = tmcField.get(rctRegistry);
                        if (tmcObj != null) {
                            Method getTrainerTeam = mobDataCls.getMethod("getTrainerTeam");
                            getTrainerTeam.setAccessible(true);
                            Class<?> rctErrorsCls = Class.forName("com.gitlab.srcmc.rctapi.api.errors.RCTErrors", true, cl);
                            Method rctErrorsCreate = rctErrorsCls.getMethod("create");
                            rctErrorsCreate.setAccessible(true);
                            Class<?> trainerModelCls = Class.forName("com.gitlab.srcmc.rctapi.api.models.TrainerModel", true, cl);
                            Method tmcToTarget = tmcObj.getClass().getMethod("toTarget", trainerModelCls, rctErrorsCls);
                            tmcToTarget.setAccessible(true);

                            ConcurrentHashMap<String, Object[]> convMap = new ConcurrentHashMap<>(pIds.size() * 2);
                            int n = pIds.size();
                            int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
                            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                                Thread t = new Thread(r, "BootHooks-RCT-Conv");
                                t.setDaemon(true);
                                return t;
                            });
                            try {
                                List<Future<?>> futs = new ArrayList<>(threads);
                                int chunk = (n + threads - 1) / threads;
                                for (int t = 0; t < threads; t++) {
                                    final int start = t * chunk;
                                    final int end = Math.min(n, start + chunk);
                                    if (start >= end) break;
                                    futs.add(pool.submit(() -> {
                                        for (int i = start; i < end; i++) {
                                            String id = pIds.get(i);
                                            Object mob = pLoaded.get(id);
                                            if (mob == null) continue;
                                            try {
                                                Object team = getTrainerTeam.invoke(mob);
                                                Object errs = rctErrorsCreate.invoke(null);
                                                Object npc = tmcToTarget.invoke(tmcObj, team, errs);
                                                convMap.put(id, new Object[]{npc, errs});
                                            } catch (Throwable ignored) {}
                                        }
                                    }));
                                }
                                for (Future<?> f : futs) {
                                    try { f.get(); } catch (Throwable ignored) {}
                                }
                            } finally {
                                pool.shutdownNow();
                            }
                            pConv = convMap;
                        }
                    } catch (Throwable ignored) {}
                }
                long tRegStart = System.nanoTime();
                int regCount = 0;
                for (String id : pIds) {
                    Object mobData = pLoaded.get(id);
                    if (mobData != null) {
                        trainerMobs.put(id, mobData);
                        Object[] conv = (pConv != null) ? pConv.get(id) : null;
                        if (conv != null && rctRegistry != null && registerNpcObj != null) {
                            try {
                                Object npc = conv[0];
                                Object errs = conv[1];
                                registerNpcObj.invoke(rctRegistry, id, npc);
                                rctErrorsCheck.invoke(errs);
                                Object oldTrainer = existingTrainers.get(id);
                                if (oldTrainer != null) {
                                    setEntity.invoke(npc, getEntity.invoke(oldTrainer));
                                }
                                regCount++;
                                continue;
                            } catch (Throwable ignored) {}
                        }
                        registerTrainer.invoke(trainerManager, id, mobData, existingTrainers);
                        regCount++;
                    }
                }
                long tEnd = System.nanoTime();
                System.out.println("[BootHooks] RCTmod PREFETCH HIT! Registered " + regCount + " trainers in "
                    + ((tEnd - t0) / 1_000_000L) + "ms (wait=" + ((tRegStart - t0) / 1_000_000L) + "ms, reg=" + ((tEnd - tRegStart) / 1_000_000L) + "ms)");
                return;
            }

            // Fallback: synchronous 12-thread parallel parse if not prefetched
            Class<?> resOutIface = Class.forName("net.minecraft.class_3262$class_7664", true, cl);
            Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
            Method getPath = idCls.getMethod("method_12832");
            getPath.setAccessible(true);
            Class<?> pathUtilsCls = Class.forName("com.gitlab.srcmc.rctmod.api.utils.PathUtils", true, cl);
            Method filenameMethod = pathUtilsCls.getMethod("filename", String.class);
            filenameMethod.setAccessible(true);

            Method listTrainerTeams = tmCls.getMethod("listTrainerTeams", resOutIface);
            listTrainerTeams.setAccessible(true);
            Method loadResource = tmCls.getMethod("loadResource", String.class, String.class, java.util.function.Consumer.class, Class.class);
            loadResource.setAccessible(true);

            List<String> ids = new ArrayList<>(2048);
            Object collector = Proxy.newProxyInstance(cl, new Class<?>[]{resOutIface}, (proxy, method, args) -> {
                if (args != null && args.length >= 1 && args[0] != null) {
                    String p = (String) getPath.invoke(args[0]);
                    String fn = (String) filenameMethod.invoke(null, p);
                    ids.add(fn);
                }
                return null;
            });
            listTrainerTeams.invoke(trainerManager, collector);

            int n = ids.size();
            if (n == 0) return;

            // Avoid duplicate local variable declarations in fallback path
            Object tmc = null;
            Method getTrainerTeam = mobDataCls.getMethod("getTrainerTeam");
            getTrainerTeam.setAccessible(true);
            Method rctErrorsCreate = null, tmcToTarget = null;
            try {
                if (rctRegistry != null) {
                    Field tmcField = rctRegistry.getClass().getDeclaredField("tmc");
                    tmcField.setAccessible(true);
                    tmc = tmcField.get(rctRegistry);
                    Class<?> rctErrorsCls = Class.forName("com.gitlab.srcmc.rctapi.api.errors.RCTErrors", true, cl);
                    rctErrorsCreate = rctErrorsCls.getMethod("create");
                    rctErrorsCreate.setAccessible(true);
                    Class<?> trainerModelCls = Class.forName("com.gitlab.srcmc.rctapi.api.models.TrainerModel", true, cl);
                    tmcToTarget = tmc.getClass().getMethod("toTarget", trainerModelCls, rctErrorsCls);
                    tmcToTarget.setAccessible(true);
                }
            } catch (Throwable ignored) {
                tmc = null;
            }
            final Object fTmc = tmc;
            final Method fRctErrorsCreate = rctErrorsCreate;
            final Method fTmcToTarget = tmcToTarget;

            ConcurrentHashMap<String, Object> loaded = new ConcurrentHashMap<>(n * 2);
            ConcurrentHashMap<String, Object[]> converted = (fTmc != null) ? new ConcurrentHashMap<>(n * 2) : null;
            int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "BootHooks-RCT");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>(threads);
                int chunk = (n + threads - 1) / threads;
                for (int t = 0; t < threads; t++) {
                    final int start = t * chunk;
                    final int end = Math.min(n, start + chunk);
                    if (start >= end) break;
                    futures.add(pool.submit(() -> {
                        for (int i = start; i < end; i++) {
                            String id = ids.get(i);
                            try {
                                java.util.function.Consumer<Object> c = mob -> {
                                    if (mob != null) {
                                        loaded.put(id, mob);
                                        if (fTmc != null) {
                                            try {
                                                Object team = getTrainerTeam.invoke(mob);
                                                Object errs = fRctErrorsCreate.invoke(null);
                                                Object npc = fTmcToTarget.invoke(fTmc, team, errs);
                                                converted.put(id, new Object[]{npc, errs});
                                            } catch (Throwable ignored) {}
                                        }
                                    }
                                };
                                loadResource.invoke(trainerManager, id, "mobs", c, mobDataCls);
                            } catch (Throwable ex) {
                                System.err.println("[BootHooks] RCT parallel load error for " + id + ": " + ex);
                            }
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
            } finally {
                pool.shutdownNow();
            }

            long tParseDone = System.nanoTime();
            // Register sequentially on Server thread to keep HashMap + TrainerRegistry 100% thread-safe
            int regCount = 0;
            for (String id : ids) {
                Object mobData = loaded.get(id);
                if (mobData != null) {
                    trainerMobs.put(id, mobData);
                    Object[] conv = (converted != null) ? converted.get(id) : null;
                    if (conv != null && rctRegistry != null) {
                        try {
                            Object npc = conv[0];
                            Object errs = conv[1];
                            registerNpcObj.invoke(rctRegistry, id, npc);
                            rctErrorsCheck.invoke(errs);
                            Object oldTrainer = existingTrainers.get(id);
                            if (oldTrainer != null) {
                                setEntity.invoke(npc, getEntity.invoke(oldTrainer));
                            }
                            regCount++;
                            continue;
                        } catch (Throwable ignored) {}
                    }
                    registerTrainer.invoke(trainerManager, id, mobData, existingTrainers);
                    regCount++;
                }
            }
            long tEnd = System.nanoTime();
            long ms = (tEnd - t0) / 1_000_000L;
            long parseMs = (tParseDone - t0) / 1_000_000L;
            long regMs = (tEnd - tParseDone) / 1_000_000L;
            System.out.println("[BootHooks] RCTmod parallel loaded " + regCount + " trainers in " + ms + "ms (parse=" + parseMs + "ms, reg=" + regMs + "ms, " + threads + " threads)");
        } catch (Throwable t) {
            System.err.println("[BootHooks] loadRctTrainersParallel failed: " + t);
            t.printStackTrace();
        }
    }

    private static final ConcurrentHashMap<Object, CompletableFuture<HashMap<Object, Object>>> preParsedJsonRegs = new ConcurrentHashMap<>();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static HashMap<Object, Object> parseJsonDataRegistryToMap(Object registry, Object manager) throws Throwable {
        ClassLoader cl = registry.getClass().getClassLoader();
        Method getResourcePath = registry.getClass().getMethod("getResourcePath");
        getResourcePath.setAccessible(true);
        String resPath = (String) getResourcePath.invoke(registry);

        Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
        Method getNamespace = idCls.getMethod("method_12836");
        getNamespace.setAccessible(true);
        Method getPath = idCls.getMethod("method_12832");
        getPath.setAccessible(true);
        Method fromNsPath = idCls.getMethod("method_60655", String.class, String.class);
        fromNsPath.setAccessible(true);

        Method listResources = manager.getClass().getMethod("method_14488", String.class, Predicate.class);
        listResources.setAccessible(true);
        Predicate<Object> pred = id -> {
            try {
                String p = (String) getPath.invoke(id);
                return p != null && p.endsWith(".json");
            } catch (Throwable t) {
                return false;
            }
        };
        Map<Object, Object> resources = (Map<Object, Object>) listResources.invoke(manager, resPath, pred);
        if (resources == null || resources.isEmpty()) {
            return new HashMap<>();
        }
        Method parseMethod = registry.getClass().getMethod("parse", BufferedReader.class, idCls);
        parseMethod.setAccessible(true);
        Class<?> resCls = Class.forName("net.minecraft.class_3298", true, cl);
        Method openStream = resCls.getMethod("method_14482");
        openStream.setAccessible(true);

        List<Map.Entry<Object, Object>> entries = new ArrayList<>(resources.size());
        for (Map.Entry<Object, Object> e : resources.entrySet()) {
            String ns = (String) getNamespace.invoke(e.getKey());
            if (!"pixelmon".equals(ns)) entries.add(e);
        }
        int n = entries.size();
        HashMap<Object, Object> data = new HashMap<>(Math.max(16, n * 2));
        if (n < 32) {
            for (Map.Entry<Object, Object> e : entries) {
                Object rawId = e.getKey();
                Object keyId = fromNsPath.invoke(null, getNamespace.invoke(rawId), nameWithoutExt((String) getPath.invoke(rawId)));
                try (InputStream is = (InputStream) openStream.invoke(e.getValue());
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8), 8192)) {
                    data.put(keyId, parseMethod.invoke(registry, br, keyId));
                }
            }
            return data;
        }
        byte[][] rawBytes = new byte[n][];
        Object[] keyIds = new Object[n];
        for (int i = 0; i < n; i++) {
            Map.Entry<Object, Object> e = entries.get(i);
            Object rawId = e.getKey();
            keyIds[i] = fromNsPath.invoke(null, getNamespace.invoke(rawId), nameWithoutExt((String) getPath.invoke(rawId)));
            try (InputStream is = (InputStream) openStream.invoke(e.getValue())) {
                rawBytes[i] = is.readAllBytes();
            }
        }
        Object[] parsedArr = new Object[n];
        int threads = Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "BootHooks-JsonPreParse");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(threads);
            int chunk = (n + threads - 1) / threads;
            for (int t = 0; t < threads; t++) {
                final int start = t * chunk;
                final int end = Math.min(n, start + chunk);
                if (start >= end) break;
                futures.add(pool.submit(() -> {
                    for (int i = start; i < end; i++) {
                        if (rawBytes[i] == null) continue;
                        try (BufferedReader br = new BufferedReader(
                                new InputStreamReader(new ByteArrayInputStream(rawBytes[i]), StandardCharsets.UTF_8), 8192)) {
                            parsedArr[i] = parseMethod.invoke(registry, br, keyIds[i]);
                        } catch (Throwable ignored) {}
                    }
                }));
            }
            for (Future<?> f : futures) {
                try { f.get(); } catch (Throwable ignored) {}
            }
        } finally {
            pool.shutdownNow();
        }
        for (int i = 0; i < n; i++) {
            if (keyIds[i] != null && parsedArr[i] != null) data.put(keyIds[i], parsedArr[i]);
        }
        return data;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void reloadJsonDataRegistryParallel(Object registry, Object manager) {
        try {
            CompletableFuture<HashMap<Object, Object>> pre = preParsedJsonRegs.remove(registry);
            if (pre != null) {
                HashMap<Object, Object> preData = pre.get();
                if (preData != null) {
                    Method reloadMapMethod = registry.getClass().getMethod("reload", Map.class);
                    reloadMapMethod.setAccessible(true);
                    reloadMapMethod.invoke(registry, preData);
                    return;
                }
            }
            ClassLoader cl = registry.getClass().getClassLoader();
            Method getResourcePath = registry.getClass().getMethod("getResourcePath");
            getResourcePath.setAccessible(true);
            String resPath = (String) getResourcePath.invoke(registry);

            Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
            Method getNamespace = idCls.getMethod("method_12836");
            getNamespace.setAccessible(true);
            Method getPath = idCls.getMethod("method_12832");
            getPath.setAccessible(true);
            Method fromNsPath = idCls.getMethod("method_60655", String.class, String.class);
            fromNsPath.setAccessible(true);

            Method listResources = manager.getClass().getMethod("method_14488", String.class, Predicate.class);
            listResources.setAccessible(true);
            Predicate<Object> pred = id -> {
                try {
                    String p = (String) getPath.invoke(id);
                    return p != null && p.endsWith(".json");
                } catch (Throwable t) {
                    return false;
                }
            };
            Map<Object, Object> resources = (Map<Object, Object>) listResources.invoke(manager, resPath, pred);
            Method parseMethod = registry.getClass().getMethod("parse", BufferedReader.class, idCls);
            parseMethod.setAccessible(true);
            Method reloadMapMethod = registry.getClass().getMethod("reload", Map.class);
            reloadMapMethod.setAccessible(true);

            if (resources == null || resources.isEmpty()) {
                reloadMapMethod.invoke(registry, new HashMap<>());
                return;
            }

            Class<?> resCls = Class.forName("net.minecraft.class_3298", true, cl);
            Method openStream = resCls.getMethod("method_14482");
            openStream.setAccessible(true);

            List<Map.Entry<Object, Object>> entries = new ArrayList<>(resources.size());
            for (Map.Entry<Object, Object> e : resources.entrySet()) {
                String ns = (String) getNamespace.invoke(e.getKey());
                if (!"pixelmon".equals(ns)) {
                    entries.add(e);
                }
            }

            int n = entries.size();
            HashMap<Object, Object> data = new HashMap<>(Math.max(16, n * 2));

            if (n < 32) {
                for (Map.Entry<Object, Object> e : entries) {
                    Object rawId = e.getKey();
                    String ns = (String) getNamespace.invoke(rawId);
                    String p = (String) getPath.invoke(rawId);
                    String baseName = nameWithoutExt(p);
                    Object keyId = fromNsPath.invoke(null, ns, baseName);
                    try (InputStream is = (InputStream) openStream.invoke(e.getValue());
                         BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8), 8192)) {
                        Object parsed = parseMethod.invoke(registry, br, keyId);
                        data.put(keyId, parsed);
                    }
                }
                reloadMapMethod.invoke(registry, data);
                return;
            }

            // Stage 1: Sequential read into byte[] to avoid ZipFile lock contention
            long tStart = System.nanoTime();
            byte[][] rawBytes = new byte[n][];
            Object[] keyIds = new Object[n];
            for (int i = 0; i < n; i++) {
                Map.Entry<Object, Object> e = entries.get(i);
                Object rawId = e.getKey();
                String ns = (String) getNamespace.invoke(rawId);
                String p = (String) getPath.invoke(rawId);
                keyIds[i] = fromNsPath.invoke(null, ns, nameWithoutExt(p));
                try (InputStream is = (InputStream) openStream.invoke(e.getValue())) {
                    rawBytes[i] = is.readAllBytes();
                }
            }
            long tReadDone = System.nanoTime();

            // Stage 2: Parallel Gson parse
            Object[] parsedArr = new Object[n];
            int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "BootHooks-JsonReg");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>(threads);
                int chunk = (n + threads - 1) / threads;
                for (int t = 0; t < threads; t++) {
                    final int start = t * chunk;
                    final int end = Math.min(n, start + chunk);
                    if (start >= end) break;
                    futures.add(pool.submit(() -> {
                        for (int i = start; i < end; i++) {
                            if (rawBytes[i] == null) continue;
                            try (BufferedReader br = new BufferedReader(
                                    new InputStreamReader(new ByteArrayInputStream(rawBytes[i]), StandardCharsets.UTF_8), 8192)) {
                                parsedArr[i] = parseMethod.invoke(registry, br, keyIds[i]);
                            } catch (Throwable ex) {
                                System.err.println("[BootHooks] JsonDataRegistry parse error " + keyIds[i] + ": " + ex);
                            }
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
            } finally {
                pool.shutdownNow();
            }
            long tParseDone = System.nanoTime();

            for (int i = 0; i < n; i++) {
                if (keyIds[i] != null && parsedArr[i] != null) {
                    data.put(keyIds[i], parsedArr[i]);
                }
            }
            reloadMapMethod.invoke(registry, data);
            long tEnd = System.nanoTime();
            long totalMs = (tEnd - tStart) / 1_000_000L;
            if (totalMs >= 150L) {
                System.out.println("[BootHooks] JsonDataRegistry '" + resPath + "' (" + n + " files): total=" + totalMs
                    + "ms (read=" + ((tReadDone - tStart) / 1_000_000L) + "ms, parse=" + ((tParseDone - tReadDone) / 1_000_000L)
                    + "ms, apply=" + ((tEnd - tParseDone) / 1_000_000L) + "ms)");
            }
        } catch (Throwable t) {
            System.err.println("[BootHooks] reloadJsonDataRegistryParallel failed: " + t);
            t.printStackTrace();
        }
    }

    private static String nameWithoutExt(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        String file = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = file.lastIndexOf('.');
        return dot >= 0 ? file.substring(0, dot) : file;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void loadRaidBossesParallel(Object reloader, Object manager) {
        long t0 = System.nanoTime();
        try {
            ClassLoader cl = reloader.getClass().getClassLoader();
            Class<?> relCls = Class.forName("com.necro.raid.dens.common.reloaders.RaidBossReloadImpl", true, cl);
            Method preLoad = relCls.getDeclaredMethod("preLoad");
            preLoad.setAccessible(true);
            Method postLoad = relCls.getDeclaredMethod("postLoad");
            postLoad.setAccessible(true);
            Method onError = relCls.getDeclaredMethod("onError", Class.forName("net.minecraft.class_2960", true, cl), Exception.class);
            onError.setAccessible(true);

            preLoad.invoke(reloader);

            Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
            Method getNamespace = idCls.getMethod("method_12836");
            getNamespace.setAccessible(true);
            Method getPath = idCls.getMethod("method_12832");
            getPath.setAccessible(true);
            Method fromNsPath = idCls.getMethod("method_60655", String.class, String.class);
            fromNsPath.setAccessible(true);

            Method listResources = manager.getClass().getMethod("method_14488", String.class, Predicate.class);
            listResources.setAccessible(true);
            Predicate<Object> pred = id -> id != null && id.toString().endsWith(".json");
            Map<Object, Object> resources = (Map<Object, Object>) listResources.invoke(manager, "raid/boss", pred);

            if (resources != null && !resources.isEmpty()) {
                Class<?> resCls = Class.forName("net.minecraft.class_3298", true, cl);
                Method openStream = resCls.getMethod("method_14482");
                openStream.setAccessible(true);

                Class<?> raidBossCls = Class.forName("com.necro.raid.dens.common.data.raid.RaidBoss", true, cl);
                Object gson = raidBossCls.getField("GSON").get(null);
                Class<?> jsonParserCls = Class.forName("com.google.gson.JsonParser", true, cl);
                Class<?> jsonElemCls = Class.forName("com.google.gson.JsonElement", true, cl);
                Method parseReader = jsonParserCls.getMethod("parseReader", Reader.class);
                parseReader.setAccessible(true);
                Method getAsJsonObj = jsonElemCls.getMethod("getAsJsonObject");
                getAsJsonObj.setAccessible(true);
                Method fromJson = gson.getClass().getMethod("fromJson", jsonElemCls, Class.class);
                fromJson.setAccessible(true);
                Method setId = raidBossCls.getMethod("setId", idCls);
                setId.setAccessible(true);
                Method applyDefaults = raidBossCls.getMethod("applyDefaults");
                applyDefaults.setAccessible(true);

                Class<?> raidRegCls = Class.forName("com.necro.raid.dens.common.registry.RaidRegistry", true, cl);
                Method register = raidRegCls.getMethod("register", raidBossCls);
                register.setAccessible(true);

                List<Map.Entry<Object, Object>> entries = new ArrayList<>(resources.entrySet());
                int n = entries.size();
                byte[][] rawBytes = new byte[n][];
                Object[] cleanIds = new Object[n];
                Object[] origIds = new Object[n];
                for (int i = 0; i < n; i++) {
                    Map.Entry<Object, Object> e = entries.get(i);
                    origIds[i] = e.getKey();
                    try {
                        String ns = (String) getNamespace.invoke(e.getKey());
                        String p = ((String) getPath.invoke(e.getKey())).replace("raid/boss/", "").replace(".json", "");
                        cleanIds[i] = fromNsPath.invoke(null, ns, p);
                        try (InputStream is = (InputStream) openStream.invoke(e.getValue())) {
                            rawBytes[i] = is.readAllBytes();
                        }
                    } catch (Exception ex) {
                        onError.invoke(reloader, origIds[i], ex);
                    }
                }

                Object[] bosses = new Object[n];
                Exception[] errs = new Exception[n];
                int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
                ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                    Thread t = new Thread(r, "BootHooks-RaidBoss");
                    t.setDaemon(true);
                    return t;
                });
                try {
                    List<Future<?>> futures = new ArrayList<>(threads);
                    int chunk = (n + threads - 1) / threads;
                    for (int t = 0; t < threads; t++) {
                        final int start = t * chunk;
                        final int end = Math.min(n, start + chunk);
                        if (start >= end) break;
                        futures.add(pool.submit(() -> {
                            for (int i = start; i < end; i++) {
                                if (rawBytes[i] == null || cleanIds[i] == null) continue;
                                try (Reader rd = new InputStreamReader(new ByteArrayInputStream(rawBytes[i]), StandardCharsets.UTF_8)) {
                                    Object elem = parseReader.invoke(null, rd);
                                    Object obj = getAsJsonObj.invoke(elem);
                                    Object boss = fromJson.invoke(gson, obj, raidBossCls);
                                    setId.invoke(boss, cleanIds[i]);
                                    applyDefaults.invoke(boss);
                                    bosses[i] = boss;
                                } catch (InvocationTargetException ite) {
                                    Throwable cause = ite.getCause();
                                    errs[i] = (cause instanceof Exception) ? (Exception) cause : new RuntimeException(cause);
                                } catch (Exception ex) {
                                    errs[i] = ex;
                                }
                            }
                        }));
                    }
                    for (Future<?> f : futures) {
                        try { f.get(); } catch (Throwable ignored) {}
                    }
                } finally {
                    pool.shutdownNow();
                }

                int count = 0;
                for (int i = 0; i < n; i++) {
                    if (errs[i] != null) {
                        onError.invoke(reloader, origIds[i], errs[i]);
                    } else if (bosses[i] != null) {
                        register.invoke(null, bosses[i]);
                        count++;
                    }
                }
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                System.out.println("[BootHooks] RaidDens parallel loaded " + count + " raid bosses in " + ms + "ms (" + threads + " threads)");
            }

            postLoad.invoke(reloader);
        } catch (Throwable t) {
            System.err.println("[BootHooks] loadRaidBossesParallel failed: " + t);
            t.printStackTrace();
        }
    }

    // Overlap CobblemonDataProvider$ServerResourceReloader into prepare phase (runs in parallel with vanilla/mod datapacks)
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static CompletableFuture<Void> overlapCobblemonServerReloader(Object reloader, Object synchronizer, Object manager) {
        long t0 = System.nanoTime();
        CompletableFuture<Object> prep = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            try {
                ClassLoader cl = reloader.getClass().getClassLoader();
                Class<?> dpCls = Class.forName("com.cobblemon.mod.common.data.CobblemonDataProvider", true, cl);
                Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cl);
                Class<?> raCls = Class.forName("net.minecraft.class_7225$class_7874", true, cl);
                Class<?> serverJsonIface = Class.forName("com.cobblemon.mod.common.api.data.ServerJsonDataRegistry", true, cl);
                Class<?> dataRegIface = Class.forName("com.cobblemon.mod.common.api.data.DataRegistry", true, cl);
                Class<?> packTypeCls = Class.forName("net.minecraft.class_3264", true, cl);
                Object serverDataType = packTypeCls.getField("field_14190").get(null);

                Field raField = reloader.getClass().getDeclaredField("registryAccess");
                raField.setAccessible(true);
                Object registryAccess = raField.get(reloader);

                Class<?> distUtils = Class.forName("com.cobblemon.mod.common.util.DistributionUtilsKt", true, cl);
                Object srv = distUtils.getMethod("server").invoke(null);
                boolean isInitial = true;
                if (srv != null) {
                    boolean running = (Boolean) srv.getClass().getMethod("method_3820").invoke(srv);
                    if (running) isInitial = false;
                }

                Collection<?> allRegs = (Collection<?>) dpCls.getMethod("access$getRegistries$p").invoke(null);
                Collection<?> reloadableRegs = (Collection<?>) dpCls.getMethod("access$getReloadableRegistries$p").invoke(null);
                Method getType = dataRegIface.getMethod("getType");
                Method getId = dataRegIface.getMethod("getId");
                Method reloadBasic = dataRegIface.getMethod("reload", rmCls);
                Method reloadServer = serverJsonIface.getMethod("reload", rmCls, raCls);

                StringBuilder sb = new StringBuilder();
                synchronized (SHOWDOWN_LOCK) {
                    for (Object reg : allRegs) {
                        if (getType.invoke(reg) != serverDataType) continue;
                        if (!isInitial && !reloadableRegs.contains(reg)) continue;
                        long rt0 = System.nanoTime();
                        if (serverJsonIface.isInstance(reg)) {
                            reloadServer.invoke(reg, manager, registryAccess);
                        } else {
                            reloadBasic.invoke(reg, manager);
                        }
                        long rms = (System.nanoTime() - rt0) / 1_000_000L;
                        if (rms >= 40L) {
                            if (sb.length() > 0) sb.append(", ");
                            sb.append(getId.invoke(reg)).append('=').append(rms).append("ms");
                        }
                    }
                }
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                System.out.println("[BootHooks] Overlapped Cobblemon ServerResourceReloader finished in " + ms + "ms [" + sb + "]");
                prep.complete(null);
            } catch (Throwable ex) {
                System.err.println("[BootHooks] Overlapped Cobblemon ServerResourceReloader error: " + ex);
                ex.printStackTrace();
                prep.completeExceptionally(ex);
            }
        }, "BootHooks-CobblemonDP");
        t.setDaemon(true);
        t.start();

        return prep.thenCompose(v -> {
            try {
                Method whenPrepared = synchronizer.getClass().getMethod("method_18352", Object.class);
                whenPrepared.setAccessible(true);
                return (CompletableFuture<Void>) whenPrepared.invoke(synchronizer, new Object[]{null});
            } catch (Throwable ex) {
                CompletableFuture<Void> f = new CompletableFuture<>();
                f.completeExceptionally(ex);
                return f;
            }
        });
    }

    // ==================== IRIS GLSL TRANSFORM PERSISTENT DISK CACHE ====================
    private static final int IRIS_CACHE_MAGIC = 0x49474C31; // "IGL1"
    private static final ConcurrentHashMap<String, Map<String, String>> irisDiskCache = new ConcurrentHashMap<>(512);
    private static volatile boolean irisCacheLoaded = false;
    private static volatile boolean irisCacheDirty = false;
    private static volatile long irisLastMissNanos = 0L;
    private static final AtomicBoolean irisSaveScheduled = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicInteger irisHits = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger irisMisses = new java.util.concurrent.atomic.AtomicInteger();

    public static void ensureIrisCacheLoaded() {
        if (irisCacheLoaded) return;
        synchronized (irisDiskCache) {
            if (irisCacheLoaded) return;
            long t0 = System.nanoTime();
            java.nio.file.Path p = java.nio.file.Paths.get("config", "boot_iris_glsl_cache.bin");
            if (java.nio.file.Files.isRegularFile(p)) {
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(java.nio.file.Files.newInputStream(p), 262144))) {
                    int magic = in.readInt();
                    if (magic == IRIS_CACHE_MAGIC) {
                        int count = in.readInt();
                        for (int i = 0; i < count; i++) {
                            String key = in.readUTF();
                            int mapSz = in.readInt();
                            Map<String, String> outMap = new HashMap<>(mapSz * 2);
                            for (int j = 0; j < mapSz; j++) {
                                String typeName = in.readUTF();
                                int len = in.readInt();
                                byte[] bytes = new byte[len];
                                in.readFully(bytes);
                                outMap.put(typeName, new String(bytes, StandardCharsets.UTF_8));
                            }
                            irisDiskCache.put(key, outMap);
                        }
                        long ms = (System.nanoTime() - t0) / 1_000_000L;
                        System.out.println("[BootHooks] Loaded Iris GLSL disk cache (" + count + " entries) in " + ms + "ms");
                    }
                } catch (Throwable t) {
                    System.err.println("[BootHooks] Failed loading Iris GLSL disk cache: " + t);
                    irisDiskCache.clear();
                }
            }
            irisCacheLoaded = true;
        }
    }

    private static String computeIrisKey(String name, Map<?, ?> inputs, Object parameters) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            updateDigestStr(md, name != null ? name : "");
            if (parameters != null) {
                updateDigestStr(md, parameters.getClass().getName());
                hashObjectFields(md, parameters, 0);
            }
            if (inputs != null) {
                TreeMap<String, String> sorted = new TreeMap<>();
                for (Map.Entry<?, ?> e : inputs.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        sorted.put(e.getKey().toString(), e.getValue().toString());
                    }
                }
                for (Map.Entry<String, String> e : sorted.entrySet()) {
                    updateDigestStr(md, e.getKey());
                    updateDigestStr(md, e.getValue());
                }
            }
            byte[] dig = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : dig) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void updateDigestStr(java.security.MessageDigest md, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        md.update((byte) (b.length >>> 24));
        md.update((byte) (b.length >>> 16));
        md.update((byte) (b.length >>> 8));
        md.update((byte) b.length);
        md.update(b);
    }

    private static void hashObjectFields(java.security.MessageDigest md, Object obj, int depth) {
        if (obj == null || depth > 3) {
            updateDigestStr(md, "null");
            return;
        }
        Class<?> c = obj.getClass();
        if (c.isPrimitive() || obj instanceof String || obj instanceof Number || obj instanceof Boolean || obj instanceof Enum<?>) {
            updateDigestStr(md, obj.toString());
            return;
        }
        if (obj instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) obj;
            TreeMap<String, String> sm = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sm.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
            for (Map.Entry<String, String> e : sm.entrySet()) {
                updateDigestStr(md, e.getKey());
                updateDigestStr(md, e.getValue());
            }
            return;
        }
        for (Class<?> cur = c; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                String fn = f.getName();
                // Skip mutable fields on Iris Parameters that are mutated during transformInternal()
                if (depth == 0 && ("name".equals(fn) || "type".equals(fn))) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    updateDigestStr(md, fn);
                    if (val == null || val instanceof String || val instanceof Number || val instanceof Boolean || val instanceof Enum<?>) {
                        updateDigestStr(md, String.valueOf(val));
                    } else if (val instanceof Map<?, ?>) {
                        hashObjectFields(md, val, depth + 1);
                    } else if (val.getClass().getName().startsWith("net.irisshaders.")) {
                        hashObjectFields(md, val, depth + 1);
                    } else {
                        updateDigestStr(md, String.valueOf(val));
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Map irisTransformLookup(String name, Map inputs, Object parameters) {
        ensureIrisCacheLoaded();
        if (irisDiskCache.isEmpty()) return null;
        String key = computeIrisKey(name, inputs, parameters);
        if (key == null) return null;
        Map<String, String> hit = irisDiskCache.get(key);
        if (hit == null) return null;
        try {
            ClassLoader cl = parameters.getClass().getClassLoader();
            Class<? extends Enum> pstCls = (Class<? extends Enum>) Class.forName("net.irisshaders.iris.pipeline.transform.PatchShaderType", true, cl);
            EnumMap result = new EnumMap(pstCls);
            for (Map.Entry<String, String> e : hit.entrySet()) {
                Enum enumKey = Enum.valueOf(pstCls, e.getKey());
                result.put(enumKey, e.getValue());
            }
            irisHits.incrementAndGet();
            if (irisHits.get() == 1) {
                System.out.println("[BootHooks] Iris GLSL disk cache FIRST HIT! (cacheSize=" + irisDiskCache.size() + ")");
            }
            return result;
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void irisTransformStore(String name, Map inputs, Object parameters, Map output) {
        if (output == null || output.isEmpty()) return;
        String key = computeIrisKey(name, inputs, parameters);
        if (key == null) return;
        Map<String, String> stored = new HashMap<>(output.size() * 2);
        for (Object entryObj : output.entrySet()) {
            Map.Entry e = (Map.Entry) entryObj;
            if (e.getKey() instanceof Enum && e.getValue() instanceof String) {
                stored.put(((Enum) e.getKey()).name(), (String) e.getValue());
            }
        }
        if (stored.isEmpty()) return;
        irisDiskCache.put(key, stored);
        irisMisses.incrementAndGet();
        irisCacheDirty = true;
        irisLastMissNanos = System.nanoTime();
        if (irisSaveScheduled.compareAndSet(false, true)) {
            Thread t = new Thread(() -> {
                try {
                    while (System.nanoTime() - irisLastMissNanos < 600_000_000L) {
                        Thread.sleep(150L);
                    }
                    saveIrisDiskCache();
                } catch (InterruptedException ignored) {
                } finally {
                    irisSaveScheduled.set(false);
                }
            }, "BootHooks-IrisCacheSave");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void saveIrisDiskCache() {
        if (!irisCacheDirty) return;
        irisCacheDirty = false;
        long t0 = System.nanoTime();
        java.nio.file.Path tmp = java.nio.file.Paths.get("config", "boot_iris_glsl_cache.bin.tmp");
        java.nio.file.Path dst = java.nio.file.Paths.get("config", "boot_iris_glsl_cache.bin");
        try {
            java.nio.file.Files.createDirectories(dst.getParent());
            Map<String, Map<String, String>> snap = new HashMap<>(irisDiskCache);
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(java.nio.file.Files.newOutputStream(tmp), 262144))) {
                out.writeInt(IRIS_CACHE_MAGIC);
                out.writeInt(snap.size());
                for (Map.Entry<String, Map<String, String>> e : snap.entrySet()) {
                    out.writeUTF(e.getKey());
                    Map<String, String> m = e.getValue();
                    out.writeInt(m.size());
                    for (Map.Entry<String, String> me : m.entrySet()) {
                        out.writeUTF(me.getKey());
                        byte[] bytes = me.getValue().getBytes(StandardCharsets.UTF_8);
                        out.writeInt(bytes.length);
                        out.write(bytes);
                    }
                }
            }
            java.nio.file.Files.move(tmp, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[BootHooks] Saved Iris GLSL disk cache (" + snap.size() + " entries, hits=" + irisHits.get() + ", misses=" + irisMisses.get() + ") in " + ms + "ms");
        } catch (Throwable t) {
            try { java.nio.file.Files.move(tmp, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING); } catch (Throwable ignored) {}
        }
    }

    // ==================== IRIS JCPP PREPROCESSOR PERSISTENT DISK CACHE ====================
    private static final int JCPP_CACHE_MAGIC = 0x4A435031; // "JCP1"
    private static final ConcurrentHashMap<String, String> jcppDiskCache = new ConcurrentHashMap<>(512);
    private static volatile boolean jcppCacheLoaded = false;
    private static volatile boolean jcppCacheDirty = false;
    private static volatile long jcppLastMissNanos = 0L;
    private static final AtomicBoolean jcppSaveScheduled = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicInteger jcppHits = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger jcppMisses = new java.util.concurrent.atomic.AtomicInteger();

    private static void ensureJcppCacheLoaded() {
        if (jcppCacheLoaded) return;
        synchronized (jcppDiskCache) {
            if (jcppCacheLoaded) return;
            long t0 = System.nanoTime();
            java.nio.file.Path p = java.nio.file.Paths.get("config", "boot_iris_jcpp_cache.bin");
            if (java.nio.file.Files.isRegularFile(p)) {
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(java.nio.file.Files.newInputStream(p), 262144))) {
                    if (in.readInt() == JCPP_CACHE_MAGIC) {
                        int count = in.readInt();
                        for (int i = 0; i < count; i++) {
                            String k = in.readUTF();
                            int len = in.readInt();
                            byte[] b = new byte[len];
                            in.readFully(b);
                            jcppDiskCache.put(k, new String(b, StandardCharsets.UTF_8));
                        }
                        long ms = (System.nanoTime() - t0) / 1_000_000L;
                        System.out.println("[BootHooks] Loaded Iris JCPP disk cache (" + count + " entries) in " + ms + "ms");
                    }
                } catch (Throwable t) {
                    jcppDiskCache.clear();
                }
            }
            jcppCacheLoaded = true;
        }
    }

    private static volatile Method stringPairKeyMethod = null;
    private static volatile Method stringPairValMethod = null;

    private static String computeJcppKey(String source, Iterable<?> envDefines) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            updateDigestStr(md, source != null ? source : "");
            if (envDefines != null) {
                for (Object pair : envDefines) {
                    if (pair == null) continue;
                    Method km = stringPairKeyMethod;
                    Method vm = stringPairValMethod;
                    if (km == null) {
                        Class<?> pc = pair.getClass();
                        try {
                            km = pc.getMethod("key");
                            vm = pc.getMethod("value");
                        } catch (NoSuchMethodException e) {
                            km = pc.getMethod("getKey");
                            vm = pc.getMethod("getValue");
                        }
                        km.setAccessible(true);
                        vm.setAccessible(true);
                        stringPairKeyMethod = km;
                        stringPairValMethod = vm;
                    }
                    updateDigestStr(md, String.valueOf(km.invoke(pair)));
                    updateDigestStr(md, String.valueOf(vm.invoke(pair)));
                }
            }
            byte[] dig = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : dig) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    public static String jcppLookup(String source, Iterable<?> envDefines) {
        ensureJcppCacheLoaded();
        if (jcppDiskCache.isEmpty()) return null;
        String key = computeJcppKey(source, envDefines);
        if (key == null) return null;
        String hit = jcppDiskCache.get(key);
        if (hit != null && jcppHits.incrementAndGet() == 1) {
            System.out.println("[BootHooks] Iris JCPP disk cache FIRST HIT! (cacheSize=" + jcppDiskCache.size() + ")");
        }
        return hit;
    }

    public static String jcppStoreRet(String result, String source, Iterable<?> envDefines) {
        jcppStore(source, envDefines, result);
        return result;
    }

    public static void jcppStore(String source, Iterable<?> envDefines, String result) {
        if (result == null) return;
        String key = computeJcppKey(source, envDefines);
        if (key == null) return;
        jcppDiskCache.put(key, result);
        jcppMisses.incrementAndGet();
        jcppCacheDirty = true;
        jcppLastMissNanos = System.nanoTime();
        if (jcppSaveScheduled.compareAndSet(false, true)) {
            Thread t = new Thread(() -> {
                try {
                    while (System.nanoTime() - jcppLastMissNanos < 600_000_000L) {
                        Thread.sleep(150L);
                    }
                    saveJcppDiskCache();
                } catch (InterruptedException ignored) {
                } finally {
                    jcppSaveScheduled.set(false);
                }
            }, "BootHooks-JcppCacheSave");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void saveJcppDiskCache() {
        if (!jcppCacheDirty) return;
        jcppCacheDirty = false;
        long t0 = System.nanoTime();
        java.nio.file.Path tmp = java.nio.file.Paths.get("config", "boot_iris_jcpp_cache.bin.tmp");
        java.nio.file.Path dst = java.nio.file.Paths.get("config", "boot_iris_jcpp_cache.bin");
        try {
            java.nio.file.Files.createDirectories(dst.getParent());
            Map<String, String> snap = new HashMap<>(jcppDiskCache);
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(java.nio.file.Files.newOutputStream(tmp), 262144))) {
                out.writeInt(JCPP_CACHE_MAGIC);
                out.writeInt(snap.size());
                for (Map.Entry<String, String> e : snap.entrySet()) {
                    out.writeUTF(e.getKey());
                    byte[] b = e.getValue().getBytes(StandardCharsets.UTF_8);
                    out.writeInt(b.length);
                    out.write(b);
                }
            }
            java.nio.file.Files.move(tmp, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[BootHooks] Saved Iris JCPP disk cache (" + snap.size() + " entries, hits=" + jcppHits.get() + ", misses=" + jcppMisses.get() + ") in " + ms + "ms");
        } catch (Throwable t) {
            try { java.nio.file.Files.move(tmp, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING); } catch (Throwable ignored) {}
        }
    }

    // ==================== PARALLEL COBBLEMON SPAWNPOOL.ONSERVERLOAD ====================
    @SuppressWarnings("unchecked")
    public static void parallelSpawnPoolServerLoad(Object spawnPool, Object server) {
        long t0 = System.nanoTime();
        try {
            Class<?> poolCls = spawnPool.getClass();
            Field detailsField = poolCls.getDeclaredField("details");
            detailsField.setAccessible(true);
            List<Object> details = (List<Object>) detailsField.get(spawnPool);
            if (details != null && !details.isEmpty()) {
                Class<?> srvCls = Class.forName("net.minecraft.server.MinecraftServer", true, poolCls.getClassLoader());
                Class<?> detailCls = Class.forName("com.cobblemon.mod.common.api.spawning.detail.SpawnDetail", true, poolCls.getClassLoader());
                Method onSrvLoad = detailCls.getMethod("onServerLoad", srvCls);
                onSrvLoad.setAccessible(true);
                int n = details.size();
                int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
                ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                    Thread t = new Thread(r, "BootHooks-SpawnPool");
                    t.setDaemon(true);
                    return t;
                });
                try {
                    List<Future<?>> futs = new ArrayList<>(threads);
                    int chunk = (n + threads - 1) / threads;
                    for (int t = 0; t < threads; t++) {
                        final int start = t * chunk;
                        final int end = Math.min(n, start + chunk);
                        if (start >= end) break;
                        futs.add(pool.submit(() -> {
                            for (int i = start; i < end; i++) {
                                try {
                                    onSrvLoad.invoke(details.get(i), server);
                                } catch (Throwable ignored) {}
                            }
                        }));
                    }
                    for (Future<?> f : futs) {
                        try { f.get(); } catch (Throwable ignored) {}
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
            Method precalc = poolCls.getMethod("precalculate");
            precalc.setAccessible(true);
            precalc.invoke(spawnPool);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[BootHooks] Parallel SpawnPool.onServerLoad finished in " + ms + "ms");
        } catch (Throwable t) {
            System.err.println("[BootHooks] parallelSpawnPoolServerLoad failed: " + t);
            t.printStackTrace();
        }
    }

    // ==================== PARALLEL VANILLA JSONDATALOADER (RECIPES, ADVANCEMENTS, LOOT TABLES) ====================
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void loadJsonDataParallel(Object manager, String dataType, Object gson, Map results) {
        long t0 = System.nanoTime();
        try {
            ClassLoader cl = gson.getClass().getClassLoader();
            Class<?> f2iCls = Class.forName("net.minecraft.class_7654", true, cl);
            Method f2iJson = f2iCls.getMethod("method_45114", String.class);
            f2iJson.setAccessible(true);
            Object converter = f2iJson.invoke(null, dataType);

            Class<?> rmCls = Class.forName("net.minecraft.class_3300", true, cl);
            Method findRes = f2iCls.getMethod("method_45113", rmCls);
            findRes.setAccessible(true);
            Map<Object, Object> files = (Map<Object, Object>) findRes.invoke(converter, manager);
            if (files == null || files.isEmpty()) return;

            Class<?> idCls = Class.forName("net.minecraft.class_2960", true, cl);
            Method toResId = f2iCls.getMethod("method_45115", idCls);
            toResId.setAccessible(true);

            Class<?> resCls = Class.forName("net.minecraft.class_3298", true, cl);
            Method openStream = resCls.getMethod("method_14482");
            openStream.setAccessible(true);

            Class<?> jsonHelperCls = Class.forName("net.minecraft.class_3518", true, cl);
            Class<?> gsonCls = Class.forName("com.google.gson.Gson", true, cl);
            Class<?> jsonElemCls = Class.forName("com.google.gson.JsonElement", true, cl);
            Method deserialize = jsonHelperCls.getMethod("method_15276", gsonCls, Reader.class, Class.class);
            deserialize.setAccessible(true);

            List<Map.Entry<Object, Object>> entries = new ArrayList<>(files.entrySet());
            int n = entries.size();

            if (n < 64) {
                for (Map.Entry<Object, Object> e : entries) {
                    Object fileId = e.getKey();
                    Object resId = toResId.invoke(converter, fileId);
                    try (InputStream is = (InputStream) openStream.invoke(e.getValue());
                         BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8), 8192)) {
                        Object elem = deserialize.invoke(null, gson, br, jsonElemCls);
                        Object prev = results.put(resId, elem);
                        if (prev != null) {
                            throw new IllegalStateException("Duplicate data file ignored with ID " + resId);
                        }
                    } catch (Throwable ex) {
                        System.err.println("[BootHooks] JsonDataLoader parse error " + resId + " (" + fileId + "): " + ex);
                    }
                }
                return;
            }

            // Stage 1: Sequential fast byte read (eliminates ZipFile lock contention)
            byte[][] rawBytes = new byte[n][];
            Object[] resIds = new Object[n];
            Object[] fileIds = new Object[n];
            for (int i = 0; i < n; i++) {
                Map.Entry<Object, Object> e = entries.get(i);
                fileIds[i] = e.getKey();
                resIds[i] = toResId.invoke(converter, fileIds[i]);
                try (InputStream is = (InputStream) openStream.invoke(e.getValue())) {
                    rawBytes[i] = is.readAllBytes();
                } catch (Throwable ex) {
                    System.err.println("[BootHooks] JsonDataLoader read error " + resIds[i] + ": " + ex);
                }
            }
            long tReadDone = System.nanoTime();

            // Stage 2: 12-thread parallel Gson parse
            Object[] parsed = new Object[n];
            int threads = Math.min(12, Math.max(2, Runtime.getRuntime().availableProcessors()));
            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "BootHooks-JsonData");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futs = new ArrayList<>(threads);
                int chunk = (n + threads - 1) / threads;
                for (int t = 0; t < threads; t++) {
                    final int start = t * chunk;
                    final int end = Math.min(n, start + chunk);
                    if (start >= end) break;
                    futs.add(pool.submit(() -> {
                        for (int i = start; i < end; i++) {
                            if (rawBytes[i] == null) continue;
                            try (BufferedReader br = new BufferedReader(
                                    new InputStreamReader(new ByteArrayInputStream(rawBytes[i]), StandardCharsets.UTF_8), 8192)) {
                                parsed[i] = deserialize.invoke(null, gson, br, jsonElemCls);
                            } catch (Throwable ex) {
                                System.err.println("[BootHooks] JsonDataLoader parse error " + resIds[i] + ": " + ex);
                            }
                        }
                    }));
                }
                for (Future<?> f : futs) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
            } finally {
                pool.shutdownNow();
            }

            // Stage 3: Sequential deterministic map put
            for (int i = 0; i < n; i++) {
                if (parsed[i] != null && resIds[i] != null) {
                    results.put(resIds[i], parsed[i]);
                }
            }
            long tEnd = System.nanoTime();
            long totalMs = (tEnd - t0) / 1_000_000L;
            if (totalMs >= 100L) {
                System.out.println("[BootHooks] Parallel JsonDataLoader '" + dataType + "' (" + n + " files): total="
                    + totalMs + "ms (read=" + ((tReadDone - t0) / 1_000_000L) + "ms, parse=" + ((tEnd - tReadDone) / 1_000_000L) + "ms)");
            }
        } catch (Throwable t) {
            System.err.println("[BootHooks] loadJsonDataParallel failed for " + dataType + ": " + t);
            t.printStackTrace();
        }
    }
}
