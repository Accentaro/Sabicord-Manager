package app.sabicord.manager;

import com.android.tools.build.apkzlib.sign.SigningExtension;
import com.android.tools.build.apkzlib.sign.SigningOptions;
import com.android.tools.build.apkzlib.zip.ZFile;
import java.io.IOException;
import java.security.cert.X509Certificate;

public final class InstallationSigner {
    // Called by the pinned patcher adapter so APKzlib can keep its nested ZIP links.
    public static void register(ZFile zip) throws IOException {
        try {
            var signer = StockPatcher.installationSigner();
            new SigningExtension(SigningOptions.builder()
                .setMinSdkVersion(28)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setCertificates(signer.getCertificates().toArray(new X509Certificate[0]))
                .setKey(signer.getPrivateKey())
                .build()).register(zip);
        } catch (Exception error) {
            throw new IOException("Cannot register Manager's installation key.", error);
        }
    }
}
