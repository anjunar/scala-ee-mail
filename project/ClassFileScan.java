import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.InvokeDynamicEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads one class file with the JDK Class-File API (build-time code): every class or member it refers to, and the
 * constructs 22.4 forbids that are not references (monitorenter, synchronized methods, volatile fields).
 *
 * <p>Written in Java, as Scala EE Reflection's scanner (Refl. 13.5), because the Scala 3.9 class-file reader fails on
 * cyclic JDK-internal classes behind {@code ClassModel.methods()}. The rules are applied by {@code ForbiddenApiScan}.
 */
public final class ClassFileScan {

    private ClassFileScan() {}

    /** Result of reading one class file. */
    public record Result(String className, List<String> references, List<String> constructs, int invokeDynamicCount) {}

    public static Result read(byte[] bytes) {
        ClassModel model = ClassFile.of().parse(bytes);
        List<String> refs = new ArrayList<>();
        List<String> constructs = new ArrayList<>();
        int indy = 0;
        for (PoolEntry e : model.constantPool()) {
            if (e instanceof ClassEntry c) {
                String n = c.asInternalName();
                if (n.startsWith("[")) descriptor(n, refs); else refs.add(n);
            } else if (e instanceof MemberRefEntry m) {
                refs.add(m.owner().asInternalName() + "." + m.name().stringValue());
                descriptor(m.type().stringValue(), refs);
            } else if (e instanceof NameAndTypeEntry nt) {
                descriptor(nt.type().stringValue(), refs);
            } else if (e instanceof MethodTypeEntry mt) {
                descriptor(mt.descriptor().stringValue(), refs);
            } else if (e instanceof InvokeDynamicEntry) {
                indy++;
            }
        }
        for (MethodModel m : model.methods()) {
            descriptor(m.methodType().stringValue(), refs);
            String name = m.methodName().stringValue();
            if (m.flags().has(AccessFlag.SYNCHRONIZED)) constructs.add("synchronized method " + name);
            Optional<CodeModel> code = m.code();
            if (code.isPresent()) {
                for (CodeElement ce : code.get()) {
                    if (ce instanceof Instruction i && (i.opcode() == Opcode.MONITORENTER || i.opcode() == Opcode.MONITOREXIT)) {
                        constructs.add(i.opcode().name().toLowerCase() + " in " + name);
                    }
                }
            }
        }
        for (FieldModel f : model.fields()) {
            descriptor(f.fieldType().stringValue(), refs);
            if (f.flags().has(AccessFlag.VOLATILE)) constructs.add("volatile field " + f.fieldName().stringValue());
        }
        return new Result(model.thisClass().asInternalName(), refs, constructs, indy);
    }

    private static void descriptor(String d, List<String> out) {
        int i = d.indexOf('L');
        while (i >= 0) {
            int end = d.indexOf(';', i);
            if (end < 0) return;
            out.add(d.substring(i + 1, end));
            i = d.indexOf('L', end);
        }
    }
}
