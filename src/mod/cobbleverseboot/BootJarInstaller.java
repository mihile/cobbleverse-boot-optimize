package cobbleverseboot;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;

public final class BootJarInstaller implements PreLaunchEntrypoint {
    private static final String BUNDLED_PATH = "/META-INF/boot.jar";
    private static final String TARGET_NAME = "boot.jar";

    @Override
    public void onPreLaunch() {
        try {
            Path configDir = FabricLoader.getInstance().getConfigDir();
            Files.createDirectories(configDir);
            Path target = configDir.resolve(TARGET_NAME);

            byte[] bundled;
            try (InputStream is = BootJarInstaller.class.getResourceAsStream(BUNDLED_PATH)) {
                if (is == null) {
                    System.err.println("[COBBLEVERSE Boot Optimizer] Bundled " + BUNDLED_PATH + " not found inside mod JAR.");
                    return;
                }
                bundled = is.readAllBytes();
            }

            if (Files.isRegularFile(target)) {
                byte[] existing = Files.readAllBytes(target);
                if (Arrays.equals(sha256(existing), sha256(bundled))) {
                    return;
                }
            }

            Path tmp = configDir.resolve(TARGET_NAME + ".tmp");
            Files.write(tmp, bundled);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException lockedEx) {
                    Files.deleteIfExists(tmp);
                    System.out.println("[COBBLEVERSE Boot Optimizer] config/boot.jar is currently in use by JVM; update will apply on next launch without -javaagent or manual replace.");
                    return;
                }
            }

            System.out.println("[COBBLEVERSE Boot Optimizer] Installed config/boot.jar (" + bundled.length + " bytes).");
            System.out.println("[COBBLEVERSE Boot Optimizer] Add '-Xverify:none -javaagent:config/boot.jar' to your JVM arguments to enable optimizations.");
        } catch (Throwable t) {
            System.err.println("[COBBLEVERSE Boot Optimizer] Failed to install config/boot.jar: " + t);
        }
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }
}
