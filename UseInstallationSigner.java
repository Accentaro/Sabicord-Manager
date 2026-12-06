import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;

class UseInstallationSigner {
    public static void main(String[] args) throws Exception {
        String patcher = "org/lsposed/patch/ApkPatcher.class";
        var zipType = ClassDesc.of("com.android.tools.build.apkzlib.zip.ZFile");
        var signer = ClassDesc.of("app.sabicord.manager.InstallationSigner");
        var expected = MethodTypeDesc.ofDescriptor("(Lcom/android/tools/build/apkzlib/zip/ZFile;II)V");
        var classFile = ClassFile.of(ClassFile.DebugElementsOption.DROP_DEBUG, ClassFile.LineNumbersOption.DROP_LINE_NUMBERS);
        try (var jar = new ZipFile(args[0]); var input = jar.getInputStream(jar.getEntry(patcher))) {
            var model = classFile.parse(input.readAllBytes());
            var method = model.methods().stream().filter(item -> matches(item, expected)).findFirst().orElseThrow();
            byte[] adapted = classFile.transformClass(model, (builder, element) -> {
                if (element.equals(method)) {
                    builder.withMethodBody("registerSigner", expected, method.flags().flagsMask(), code -> code
                        .aload(1).invokestatic(signer, "register", MethodTypeDesc.ofDescriptor("(" + zipType.descriptorString() + ")V"))
                        .return_());
                } else {
                    builder.with(element);
                }
            });
            var output = Path.of(args[1]).resolve(patcher);
            Files.createDirectories(output.getParent());
            Files.write(output, adapted);
            batchNestedLinks(jar, Path.of(args[1]), classFile);
        }
    }

    private static boolean matches(MethodModel method, MethodTypeDesc expected) {
        return method.methodName().equalsString("registerSigner") && method.methodTypeSymbol().equals(expected);
    }

    private static void batchNestedLinks(ZipFile jar, Path classes, ClassFile classFile) throws Exception {
        String name = "com/android/tools/build/apkzlib/zip/ZFile.class";
        var zip = ClassDesc.of("com.android.tools.build.apkzlib.zip.ZFile");
        var entry = ClassDesc.of("com.android.tools.build.apkzlib.zip.StoredEntry");
        var hint = ClassDesc.of("com.android.tools.build.apkzlib.zip.ZFile$PositionHint");
        var batch = ClassDesc.of("com.android.tools.build.apkzlib.zip.NestedLinkBatch");
        try (var input = jar.getInputStream(jar.getEntry(name))) {
            var model = classFile.parse(input.readAllBytes());
            var addLink = model.methods().stream().filter(method -> method.methodName().equalsString("addNestedLink"))
                .findFirst().orElseThrow();
            var realign = model.methods().stream().filter(method -> method.methodName().equalsString("realign")
                && method.methodType().equalsString("()Z")).findFirst().orElseThrow();
            byte[] adapted = classFile.transformClass(model, (builder, element) -> {
                if (element.equals(addLink)) {
                    // Preserve validation and insertion into linkingEntries, then defer re-positioning the origin.
                    boolean[] added = {false};
                    builder.transformMethod(addLink, MethodTransform.transformingCode((code, instruction) -> {
                        if (added[0]) return;
                        code.with(instruction);
                        if (instruction instanceof InvokeInstruction invoke && invoke.opcode() == Opcode.INVOKEINTERFACE
                            && invoke.owner().asInternalName().equals("java/util/List") && invoke.name().equalsString("add")) {
                            code.pop().aload(1).aload(7)
                                .invokestatic(batch, "add", MethodTypeDesc.ofDescriptor("(" + entry.descriptorString().repeat(2) + ")V"))
                                .return_();
                            added[0] = true;
                        }
                    }));
                    if (!added[0]) throw new IllegalStateException("Pinned nested-link code changed");
                } else if (element.equals(realign)) {
                    builder.transformMethod(realign, MethodTransform.transformingCode(new CodeTransform() {
                        @Override public void atStart(java.lang.classfile.CodeBuilder code) {
                            int origin = code.allocateLocal(java.lang.classfile.TypeKind.REFERENCE);
                            var next = code.newLabel();
                            code.invokestatic(batch, "flush", MethodTypeDesc.of(entry)).astore(origin)
                                .aload(origin).ifnull(next).aload(0).aload(origin).getstatic(hint, "LOWEST_OFFSET", hint)
                                .invokevirtual(zip, "reAdd", MethodTypeDesc.ofDescriptor("(" + entry.descriptorString()
                                    + hint.descriptorString() + ")V")).labelBinding(next);
                        }
                        @Override public void accept(java.lang.classfile.CodeBuilder code, java.lang.classfile.CodeElement instruction) {
                            code.with(instruction);
                        }
                    }));
                } else {
                    builder.with(element);
                }
            });
            Files.write(classes.resolve(name), adapted);
        }
    }
}
