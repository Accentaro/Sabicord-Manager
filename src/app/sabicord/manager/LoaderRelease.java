package app.sabicord.manager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

final class LoaderRelease {
    final String version;
    final String digest;
    final Path module;

    private LoaderRelease(String version, String digest, Path module) {
        this.version = version;
        this.digest = digest;
        this.module = module;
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

    static LoaderRelease latest(Path cache) throws Exception {
        String site = "https://accentaro.github.io/SabiCord/";
        var index = connect(site + "loader.json");
        JSONObject metadata;
        try {
            if (index.getResponseCode() == 404) return null;
            try (var in = index.getInputStream()) {
                metadata = new JSONObject(new String(read(in, 65536), StandardCharsets.UTF_8));
            }
        } finally { index.disconnect(); }
        String version = metadata.getString("release");
        String digest = metadata.getString("moduleSha256");
        if (metadata.getInt("format") != 1 || metadata.getInt("phoenixBuild") != 357200 || !digest.matches("[0-9a-f]{64}") ||
                !version.matches("[0-9]+[.][0-9]+[.][0-9]+(?:[-.][0-9A-Za-z.-]+)?"))
            throw new IOException("Invalid published loader metadata.");
        Path module = cache.resolve("pages-loader.apk");
        if (!Files.isRegularFile(module) || !StockPatcher.digest(module).equals(digest)) {
            Path temp = Files.createTempFile(cache, "loader-", ".apk");
            try {
                var connection = connect(site + "loaders/" + digest + ".apk");
                try (var in = connection.getInputStream(); var out = Files.newOutputStream(temp)) {
                    StockPatcher.copy(in, out, 32 << 20);
                } finally { connection.disconnect(); }
                if (!StockPatcher.digest(temp).equals(digest)) throw new IOException("Loader checksum mismatch.");
                Files.move(temp, module, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temp); }
        }
        return new LoaderRelease(version, digest, module);
    }
}
