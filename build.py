"""Build Sabicord Manager for local QA or a signed release."""

import argparse
import hashlib
import io
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
from zipfile import ZIP_STORED, ZipFile


ROOT = Path(__file__).resolve().parent
PATCHER_SHA256 = "d238fdc414d121b7fa454d8b4ccf420df3a8c97d563761861ff92bd9c5da2165"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("sdk", "java-home", "patcher", "module", "work"):
        parser.add_argument(f"--{option}", type=Path, required=True)
    parser.add_argument("--version", help="Build a non-debuggable release with this version")
    parser.add_argument("--version-code", type=int)
    parser.add_argument("--keystore", type=Path)
    parser.add_argument("--key-alias", default="sabicord-manager")
    parser.add_argument("--module-sha256")
    args = parser.parse_args()
    if args.version:
        if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?", args.version):
            parser.error("Invalid release version")
        if args.version_code is None or not 2 <= args.version_code <= 2100000000:
            parser.error("Release version code must be between 2 and 2100000000")
        if args.keystore is None or not args.keystore.is_file() or not os.environ.get("MANAGER_SIGNING_PASSWORD"):
            parser.error("Release signing requires --keystore and MANAGER_SIGNING_PASSWORD")
        if not args.module_sha256 or not re.fullmatch(r"[0-9a-f]{64}", args.module_sha256):
            parser.error("Release builds require --module-sha256 from published loader metadata")
        if hashlib.sha256(args.module.read_bytes()).hexdigest() != args.module_sha256:
            parser.error("Loader checksum mismatch")
    elif args.version_code is not None or args.keystore is not None or args.module_sha256 is not None:
        parser.error("Release options require --version")
    if hashlib.sha256(args.patcher.read_bytes()).hexdigest() != PATCHER_SHA256:
        parser.error("LSPatch JAR does not match the pinned build")
    with ZipFile(args.module) as loader:
        with ZipFile(io.BytesIO(loader.read("assets/sabicord/bundled.zip"))) as bundled:
            if args.version:
                if not bundled.namelist() or bundled.testzip() is not None:
                    parser.error("Published loader has an empty or damaged package bundle")
            elif len(bundled.namelist()) != 12:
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

    signer = sdk_tools / "lib/apksigner.jar"
    if args.version:
        run(java, "--enable-native-access=ALL-UNNAMED", "-jar", signer, "verify", args.module)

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
    manifest = ROOT / "AndroidManifest.xml"
    if args.version:
        android = "{http://schemas.android.com/apk/res/android}"
        ET.register_namespace("android", android[1:-1])
        document = ET.parse(manifest)
        document.getroot().set(android + "versionName", args.version)
        document.getroot().set(android + "versionCode", str(args.version_code))
        document.getroot().find("application").set(android + "debuggable", "false")
        manifest = work / "AndroidManifest.xml"
        document.write(manifest, encoding="utf-8", xml_declaration=True)
    run(aapt, "link", "-I", platform, "--manifest", manifest, "-o", unsigned, resources)
    with ZipFile(unsigned, "a", compression=ZIP_STORED) as archive, ZipFile(args.patcher) as patcher:
        for dex in sorted(dex_out.glob("classes*.dex")):
            archive.write(dex, dex.name)
        for name in patcher.namelist():
            if name == "assets/public.xml" or name.startswith("assets/lspatch/") and not name.endswith("/"):
                archive.writestr(name, patcher.read(name))
        archive.write(args.module, "assets/module.apk")

    aligned = work / "aligned.apk"
    output = work / ("Sabicord-Manager.apk" if args.version else "Sabicord-Manager-QA.apk")
    run(sdk_tools / f"zipalign{suffix}", "-P", "16", "4", unsigned, aligned)
    qa_key = work.parent / "manager-qa.p12"
    if not args.version and not qa_key.exists():
        run(keytool, "-genkeypair", "-keystore", qa_key, "-storetype", "PKCS12", "-storepass", "android",
            "-alias", "manager-qa", "-keyalg", "RSA", "-dname", "CN=Sabicord Manager QA", "-validity", "365")
    signing = ["--ks", args.keystore, "--ks-key-alias", args.key_alias,
        "--ks-pass", "env:MANAGER_SIGNING_PASSWORD", "--key-pass", "env:MANAGER_SIGNING_PASSWORD"] if args.version else [
        "--ks", qa_key, "--ks-pass", "pass:android"]
    run(java, "--enable-native-access=ALL-UNNAMED", "-jar", signer, "sign", *signing, "--out", output, aligned)
    run(java, "--enable-native-access=ALL-UNNAMED", "-jar", signer, "verify", output)
    run(sdk_tools / f"zipalign{suffix}", "-c", "-P", "16", "4", output)
    digest = hashlib.sha256(output.read_bytes()).hexdigest()
    if args.version:
        output.with_suffix(".apk.sha256").write_text(f"{digest}  {output.name}\n", encoding="utf-8")
    print(f"{output}\nSHA-256 {digest}")


if __name__ == "__main__":
    main()
