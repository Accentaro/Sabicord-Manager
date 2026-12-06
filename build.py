"""Build the local Android Manager QA APK with a test-only Sabicord module."""

import argparse
import hashlib
import io
import os
from pathlib import Path
import subprocess
from zipfile import ZIP_STORED, ZipFile


ROOT = Path(__file__).resolve().parent
PATCHER_SHA256 = "d238fdc414d121b7fa454d8b4ccf420df3a8c97d563761861ff92bd9c5da2165"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("sdk", "java-home", "patcher", "module", "work"):
        parser.add_argument(f"--{option}", type=Path, required=True)
    args = parser.parse_args()
    if hashlib.sha256(args.patcher.read_bytes()).hexdigest() != PATCHER_SHA256:
        parser.error("LSPatch JAR does not match the pinned build")
    with ZipFile(args.module) as loader:
        with ZipFile(io.BytesIO(loader.read("assets/sabicord/bundled.zip"))) as bundled:
            if len(bundled.namelist()) != 12:
                parser.error("Expected nine plugin and three theme packages in the QA loader")

    work = args.work.resolve()
    work.mkdir(exist_ok=False)
    sdk = args.sdk.resolve()
    jdk = args.java_home.resolve()
    sdk_tools = sdk / "build-tools/36.1.0"
    platform = sdk / "platforms/android-36/android.jar"
    suffix = ".exe" if os.name == "nt" else ""
    java = jdk / "bin" / f"java{suffix}"
    keytool = jdk / "bin" / f"keytool{suffix}"
    javac = jdk / "bin" / f"javac{suffix}"
    env = {**os.environ, "JAVA_HOME": str(jdk)}

    def run(*command):
        subprocess.run(command, env=env, check=True)

    classes = work / "classes"
    dex_out = work / "dex"
    classes.mkdir()
    dex_out.mkdir()
    classpath = os.pathsep.join(map(str, (platform, args.patcher.resolve())))
    run(javac, "-encoding", "UTF-8", "--release", "11", "-cp", classpath, "-d", classes,
        *sorted((ROOT / "src").rglob("*.java")))
    # Keep the pinned patcher's nested ZIP layout by signing with the final key.
    run(java, ROOT / "UseInstallationSigner.java", args.patcher, classes)
    bytecode = work / "app-classes.jar"
    with ZipFile(bytecode, "w") as archive, ZipFile(args.patcher) as patcher:
        for cls in classes.rglob("*.class"):
            archive.write(cls, cls.relative_to(classes).as_posix())
        for name in patcher.namelist():
            if name.endswith(".class") and not name.startswith("META-INF/") and name != "module-info.class" and not (classes / name).is_file():
                archive.writestr(name, patcher.read(name))
    run(java, "-cp", sdk_tools / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "31",
        "--lib", platform, "--output", dex_out, bytecode)


    unsigned = work / "unsigned.apk"
    resources = work / "resources.zip"
    aapt = sdk_tools / f"aapt2{suffix}"
    run(aapt, "compile", "--dir", ROOT / "res", "-o", resources)
    run(aapt, "link", "-I", platform, "--manifest", ROOT / "AndroidManifest.xml", "-o", unsigned, resources)
    with ZipFile(unsigned, "a", compression=ZIP_STORED) as archive, ZipFile(args.patcher) as patcher:
        for dex in sorted(dex_out.glob("classes*.dex")):
            archive.write(dex, dex.name)
        for name in patcher.namelist():
            if name == "assets/public.xml" or name.startswith("assets/lspatch/") and not name.endswith("/"):
                archive.writestr(name, patcher.read(name))
        archive.write(args.module, "assets/module.apk")

    aligned = work / "aligned.apk"
    output = work / "Sabicord-Manager-QA.apk"
    run(sdk_tools / f"zipalign{suffix}", "-P", "16", "4", unsigned, aligned)
    qa_key = work.parent / "manager-qa.p12"
    if not qa_key.exists():
        run(keytool, "-genkeypair", "-keystore", qa_key, "-storetype", "PKCS12", "-storepass", "android",
            "-alias", "manager-qa", "-keyalg", "RSA", "-dname", "CN=Sabicord Manager QA", "-validity", "365")
    signer = sdk_tools / "lib/apksigner.jar"
    run(java, "--enable-native-access=ALL-UNNAMED", "-jar", signer, "sign", "--ks", qa_key,
        "--ks-pass", "pass:android", "--out", output, aligned)
    run(java, "--enable-native-access=ALL-UNNAMED", "-jar", signer, "verify", output)
    print(f"{output}\nSHA-256 {hashlib.sha256(output.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
