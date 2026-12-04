package io.github.christian8799.thatsaban;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AutoUpdater {
    private static final String REPOSITORY = "Christian8799/that-is-a-ban";
    private static final String USER_AGENT = "ThatsABan-AutoUpdater/1.0";
    private static final Pattern COMMIT_SHA = Pattern.compile("\"sha\"\\s*:\\s*\"([0-9a-f]{40})\"");
    private static final Pattern CHECKSUM = Pattern.compile("^([0-9a-fA-F]{64})\\s+.*$", Pattern.MULTILINE);
    private static final int MAX_JAR_BYTES = 100 * 1024 * 1024;

    private final ThatsABan plugin;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    AutoUpdater(ThatsABan plugin) {
        this.plugin = plugin;
    }

    void checkForUpdates() {
        if (!plugin.getConfig().getBoolean("updater.enabled", true)) return;

        try {
            String installedCommit = installedCommit();
            if (installedCommit == null || !installedCommit.matches("[0-9a-f]{40}")) {
                plugin.getLogger().info("Auto-updater: this build has no Git commit metadata; update check skipped.");
                return;
            }

            String latestCommit = latestMainCommit();
            if (installedCommit.equals(latestCommit)) {
                plugin.getLogger().info("Auto-updater: already running the latest main-branch build.");
                return;
            }

            String assetBase = "https://github.com/" + REPOSITORY + "/releases/download/main-" + latestCommit
                    + "/ThatsABan.jar";
            byte[] checksumFile = getBytes(assetBase + ".sha256", 4096);
            Matcher checksumMatcher = CHECKSUM.matcher(new String(checksumFile, StandardCharsets.UTF_8));
            if (!checksumMatcher.find()) {
                throw new IOException("The published SHA-256 checksum is missing or invalid.");
            }
            byte[] jarBytes = getBytes(assetBase, MAX_JAR_BYTES);
            String actualHash = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(jarBytes));
            if (!actualHash.equalsIgnoreCase(checksumMatcher.group(1))) {
                throw new IOException("Downloaded JAR failed SHA-256 verification.");
            }

            Path currentJar = Path.of(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(currentJar)) throw new IOException("Could not locate the installed plugin JAR.");
            Path updateDirectory = currentJar.getParent().resolve("update");
            Files.createDirectories(updateDirectory);
            Path stagedJar = updateDirectory.resolve(currentJar.getFileName().toString());
            Path temporaryJar = Files.createTempFile(updateDirectory, "thatsaban-", ".tmp");
            try {
                Files.write(temporaryJar, jarBytes);
                verifyPluginJar(temporaryJar);
                try {
                    Files.move(temporaryJar, stagedJar, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporaryJar, stagedJar, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporaryJar);
            }

            plugin.getLogger().info("Auto-updater: staged main-branch build " + latestCommit.substring(0, 7)
                    + " in plugins/update/. It will be installed on the next full server restart.");
        } catch (Exception ex) {
            plugin.getLogger().warning("Auto-updater: update check failed; the currently installed plugin was left untouched. "
                    + ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }

    private String installedCommit() throws IOException {
        try (InputStream input = plugin.getResource("build-info.properties")) {
            if (input == null) return null;
            java.util.Properties properties = new java.util.Properties();
            properties.load(input);
            return properties.getProperty("build-commit");
        }
    }

    private String latestMainCommit() throws IOException, InterruptedException {
        byte[] response = getBytes("https://api.github.com/repos/" + REPOSITORY + "/commits/main", 256 * 1024);
        Matcher matcher = COMMIT_SHA.matcher(new String(response, StandardCharsets.UTF_8));
        if (!matcher.find()) throw new IOException("GitHub did not return the main-branch commit SHA.");
        return matcher.group(1);
    }

    private byte[] getBytes(String url, int maxBytes) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .GET()
                .build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("GitHub returned HTTP " + response.statusCode() + " for " + url);
            }
            byte[] bytes = body.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) throw new IOException("GitHub response exceeded the size limit.");
            return bytes;
        }
    }

    private void verifyPluginJar(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            var descriptor = jar.getJarEntry("plugin.yml");
            if (descriptor == null) throw new IOException("Downloaded file has no plugin.yml.");
            try (InputStream input = jar.getInputStream(descriptor)) {
                String pluginYaml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                if (!pluginYaml.lines().anyMatch(line -> line.trim().equals("name: ThatsABan"))) {
                    throw new IOException("Downloaded JAR is not the ThatsABan plugin.");
                }
            }
        }
    }
}
