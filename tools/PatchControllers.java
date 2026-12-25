import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class PatchControllers {
    private static final Target[] TARGETS = {
        new Target("ia", 249, 211, 248),
        new Target("nj", 278, 240, 277)
    };

    private PatchControllers() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException(
                "Usage: PatchControllers <minecraft.jar> <output-directory>");
        }

        Path outputDirectory = Paths.get(args[1]);
        Files.createDirectories(outputDirectory);
        try (ZipFile jar = new ZipFile(args[0])) {
            for (Target target : TARGETS) {
                byte[] classBytes = readClass(jar, target.className + ".class");
                ClassFile classFile = new ClassFile(classBytes, target);
                classFile.removePostBreakDelay();
                Files.write(outputDirectory.resolve(target.className + ".class"), classBytes);
            }
        }
    }

    private static byte[] readClass(ZipFile jar, String entryName) throws IOException {
        ZipEntry entry = jar.getEntry(entryName);
        if (entry == null) {
            throw new IOException("Required Alpha controller is missing: " + entryName);
        }
        try (InputStream input = jar.getInputStream(entry);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static final class Target {
        final String className;
        final int codeLength;
        final int cooldownOpcodeOffset;
        final int branchTarget;

        Target(String className, int codeLength, int cooldownOpcodeOffset, int branchTarget) {
            this.className = className;
            this.codeLength = codeLength;
            this.cooldownOpcodeOffset = cooldownOpcodeOffset;
            this.branchTarget = branchTarget;
        }
    }

    private static final class ClassFile {
        private final byte[] bytes;
        private final Target target;
        private final Cursor cursor;
        private CpEntry[] constantPool;
        private int membersStart;
        private int matchingMethods;
        private int matchingCodeAttributes;

        ClassFile(byte[] bytes, Target target) throws IOException {
            this.bytes = bytes;
            this.target = target;
            this.cursor = new Cursor(bytes, 0, bytes.length);
            parseHeaderAndConstantPool();
        }

        void removePostBreakDelay() throws IOException {
            cursor.position = membersStart;
            cursor.skipMembers();
            int methodCount = cursor.readU2();

            for (int i = 0; i < methodCount; i++) {
                cursor.readU2();
                String methodName = utf8(cursor.readU2());
                String descriptor = utf8(cursor.readU2());
                int attributeCount = cursor.readU2();

                for (int a = 0; a < attributeCount; a++) {
                    String attributeName = utf8(cursor.readU2());
                    long attributeLength = cursor.readU4();
                    int attributeStart = cursor.position;
                    if ("c".equals(methodName) && "(IIII)V".equals(descriptor)
                            && "Code".equals(attributeName)) {
                        matchingCodeAttributes++;
                        patchCodeAttribute(attributeStart, attributeLength);
                    }
                    cursor.position = checkedEnd(attributeStart, attributeLength);
                }

                if ("c".equals(methodName) && "(IIII)V".equals(descriptor)) {
                    matchingMethods++;
                }
            }

            if (matchingMethods != 1 || matchingCodeAttributes != 1) {
                throw new IOException("Expected one concrete " + target.className
                    + ".c(IIII)V method; found methods=" + matchingMethods
                    + ", Code attributes=" + matchingCodeAttributes);
            }
        }

        private void parseHeaderAndConstantPool() throws IOException {
            if (cursor.readU4() != 0xCAFEBABEL) {
                throw new IOException("Input is not a valid Java class file");
            }
            cursor.readU2();
            int majorVersion = cursor.readU2();
            if (majorVersion != 49) {
                throw new IOException("Unexpected class-file version for " + target.className
                    + ": " + majorVersion + " (expected Alpha Java 5 class version 49)");
            }

            int count = cursor.readU2();
            constantPool = new CpEntry[count];
            for (int i = 1; i < count; i++) {
                int tag = cursor.readU1();
                CpEntry entry = new CpEntry(tag);
                constantPool[i] = entry;
                switch (tag) {
                    case 1:
                        int length = cursor.readU2();
                        entry.text = new String(cursor.readBytes(length), "UTF-8");
                        break;
                    case 3:
                    case 4:
                        entry.value = cursor.readU4();
                        break;
                    case 5:
                    case 6:
                        cursor.skip(8);
                        i++;
                        break;
                    case 7:
                    case 8:
                    case 16:
                    case 19:
                    case 20:
                        entry.first = cursor.readU2();
                        break;
                    case 9:
                    case 10:
                    case 11:
                    case 12:
                    case 17:
                    case 18:
                        entry.first = cursor.readU2();
                        entry.second = cursor.readU2();
                        break;
                    case 15:
                        entry.first = cursor.readU1();
                        entry.second = cursor.readU2();
                        break;
                    default:
                        throw new IOException("Unsupported constant-pool tag: " + tag);
                }
            }

            cursor.readU2();
            int thisClass = cursor.readU2();
            cursor.readU2();
            String actualName = className(thisClass);
            if (!target.className.equals(actualName)) {
                throw new IOException("Expected class " + target.className
                    + " but found " + actualName);
            }
            int interfaceCount = cursor.readU2();
            cursor.skip(interfaceCount * 2L);
            membersStart = cursor.position;
        }

        private void patchCodeAttribute(int attributeStart, long attributeLength)
                throws IOException {
            int attributeEnd = checkedEnd(attributeStart, attributeLength);
            Cursor codeCursor = new Cursor(bytes, attributeStart, attributeEnd);
            codeCursor.readU2();
            codeCursor.readU2();
            long codeLengthLong = codeCursor.readU4();
            if (codeLengthLong > Integer.MAX_VALUE) {
                throw new IOException("Invalid " + target.className + ".c() code length");
            }
            int codeLength = (int) codeLengthLong;
            int codeStart = codeCursor.position;
            if (codeStart + codeLength > attributeEnd || codeLength != target.codeLength) {
                throw new IOException("Unrecognised " + target.className
                    + ".c(IIII)V bytecode length: " + codeLength);
            }

            int offset = target.cooldownOpcodeOffset;
            requireCodeByte(codeStart, offset - 1, 0x2A, "post-break counter receiver");
            requireCodeByte(codeStart, offset, 0x08, "five-tick counter constant");
            requireCodeByte(codeStart, offset + 1, 0xB5, "post-break counter assignment");
            int fieldIndex = readU2(codeStart + offset + 2);
            requireFieldReference(fieldIndex, target.className, "i", "I");

            int branchOffset = offset + 4;
            requireCodeByte(codeStart, branchOffset, 0xA7, "post-break branch");
            int branchDelta = (short) readU2(codeStart + branchOffset + 1);
            if (branchOffset + branchDelta != target.branchTarget) {
                throw new IOException("Unexpected post-break branch target in "
                    + target.className + ".c(IIII)V");
            }

            bytes[codeStart + offset] = 0x03;
        }

        private void requireCodeByte(int codeStart, int offset, int expected, String description)
                throws IOException {
            int actual = bytes[codeStart + offset] & 0xFF;
            if (actual != expected) {
                throw new IOException("Unexpected bytecode in " + target.className + ".c(): "
                    + description + " at offset " + offset + " (found 0x"
                    + Integer.toHexString(actual) + ")");
            }
        }

        private void requireFieldReference(int index, String owner, String name,
                                           String descriptor) throws IOException {
            CpEntry reference = cpEntry(index, 9);
            String actualOwner = className(reference.first);
            CpEntry nameAndType = cpEntry(reference.second, 12);
            String actualName = utf8(nameAndType.first);
            String actualDescriptor = utf8(nameAndType.second);
            if (!owner.equals(actualOwner) || !name.equals(actualName)
                    || !descriptor.equals(actualDescriptor)) {
                throw new IOException("Unexpected cooldown field reference: " + actualOwner
                    + "." + actualName + ":" + actualDescriptor);
            }
        }

        private CpEntry cpEntry(int index, int expectedTag) throws IOException {
            if (index <= 0 || index >= constantPool.length || constantPool[index] == null
                    || constantPool[index].tag != expectedTag) {
                throw new IOException("Unexpected constant-pool reference at index " + index);
            }
            return constantPool[index];
        }

        private String className(int classIndex) throws IOException {
            return utf8(cpEntry(classIndex, 7).first);
        }

        private String utf8(int index) throws IOException {
            CpEntry entry = cpEntry(index, 1);
            return entry.text;
        }

        private int readU2(int offset) {
            return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
        }

        private int checkedEnd(int start, long length) throws IOException {
            long end = start + length;
            if (length < 0 || end < start || end > bytes.length) {
                throw new IOException("Invalid class-file attribute length");
            }
            return (int) end;
        }
    }

    private static final class CpEntry {
        final int tag;
        int first;
        int second;
        long value;
        String text;

        CpEntry(int tag) {
            this.tag = tag;
        }
    }

    private static final class Cursor {
        final byte[] bytes;
        final int limit;
        int position;

        Cursor(byte[] bytes, int start, int limit) {
            this.bytes = bytes;
            this.position = start;
            this.limit = limit;
        }

        int readU1() throws IOException {
            requireAvailable(1);
            return bytes[position++] & 0xFF;
        }

        int readU2() throws IOException {
            requireAvailable(2);
            int value = ((bytes[position] & 0xFF) << 8) | (bytes[position + 1] & 0xFF);
            position += 2;
            return value;
        }

        long readU4() throws IOException {
            requireAvailable(4);
            long value = ((long) (bytes[position] & 0xFF) << 24)
                | ((long) (bytes[position + 1] & 0xFF) << 16)
                | ((long) (bytes[position + 2] & 0xFF) << 8)
                | (long) (bytes[position + 3] & 0xFF);
            position += 4;
            return value;
        }

        byte[] readBytes(int count) throws IOException {
            requireAvailable(count);
            byte[] result = new byte[count];
            System.arraycopy(bytes, position, result, 0, count);
            position += count;
            return result;
        }

        void skip(long count) throws IOException {
            long next = position + count;
            if (count < 0 || next < position || next > limit) {
                throw new IOException("Truncated class file");
            }
            position = (int) next;
        }

        void skipMembers() throws IOException {
            int fieldCount = readU2();
            for (int i = 0; i < fieldCount; i++) {
                readU2();
                readU2();
                readU2();
                skipAttributes();
            }
        }

        private void skipAttributes() throws IOException {
            int attributeCount = readU2();
            for (int i = 0; i < attributeCount; i++) {
                readU2();
                skip(readU4());
            }
        }

        private void requireAvailable(int count) throws IOException {
            if (count < 0 || position + count > limit) {
                throw new IOException("Truncated class file");
            }
        }
    }
}
