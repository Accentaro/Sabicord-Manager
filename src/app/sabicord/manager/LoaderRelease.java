package app.sabicord.manager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

final class LoaderRelease {
    final String version;
    final String digest;
    final JSONArray builds;
    private final JSONArray activationBuilds;
    private static final String SITE = "https://accentaro.github.io/SabiCord/";

    private LoaderRelease(String version, String digest, JSONArray builds, JSONArray activationBuilds) {
        this.version = version;
        this.digest = digest;
        this.builds = builds;
        this.activationBuilds = activationBuilds;
    }

    private static byte[] read(java.io.InputStream in, long limit) throws IOException {
        var output = new ByteArrayOutputStream();
        StockPatcher.copy(in, output, limit);
        return output.toByteArray();
    }

    private static HttpsURLConnection connect(String url) throws IOException {
        var connection = (HttpsURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("User-Agent", "Sabicord-Manager");
        return connection;
    }

    static LoaderRelease latest() throws Exception {
        var index = connect(SITE + "loader.json");
        JSONObject metadata;
        try {
            if (index.getResponseCode() == 404) return null;
            try (var in = index.getInputStream()) {
                metadata = new JSONObject(new String(read(in, 65536), StandardCharsets.UTF_8));
            }
        } finally { index.disconnect(); }
        String version = metadata.getString("release");
        String digest = metadata.getString("moduleSha256");
        if (metadata.getInt("format") != 1 || !digest.matches("[0-9a-f]{64}") ||
                !version.matches("[0-9]+[.][0-9]+[.][0-9]+(?:[-.][0-9A-Za-z.-]+)?"))
            throw new IOException("Invalid published loader metadata.");
        var builds = metadata.getJSONArray("phoenixBuilds");
        if (builds.length() == 0) throw new IOException("No supported Discord builds published.");
        for (int i = 0; i < builds.length(); i++) {
            if (builds.getLong(i) <= 0) throw new IOException("Invalid published Discord build.");
        }
        return new LoaderRelease(version, digest, builds, metadata.optJSONArray("phoenixActivationBuilds"));
    }

    boolean supports(long build) {
        return containsBuild(builds, build);
    }

    /** Builds whose install needs the ARM64 client library; Phoenix activation itself is attempted for every build. */
    boolean requiresPhoenixArm64(long build) {
        return containsBuild(activationBuilds, build);
    }

    private static boolean containsBuild(JSONArray builds, long build) {
        if (builds == null) return false;
        for (int i = 0; i < builds.length(); i++) {
            if (builds.optLong(i) == build) return true;
        }
        return false;
    }

    Path download(Path cache) throws Exception {
        Path module = cache.resolve("pages-loader-" + digest + ".apk");
        if (!Files.isRegularFile(module) || !StockPatcher.digest(module).equals(digest)) {
            Path temp = Files.createTempFile(cache, "loader-", ".apk");
            try {
                var connection = connect(SITE + "loaders/" + digest + ".apk");
                try (var in = connection.getInputStream(); var out = Files.newOutputStream(temp)) {
                    StockPatcher.copy(in, out, 32 << 20);
                } finally { connection.disconnect(); }
                if (!StockPatcher.digest(temp).equals(digest)) throw new IOException("Loader checksum mismatch.");
                Files.move(temp, module, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temp); }
        }
        return module;
    }
}
