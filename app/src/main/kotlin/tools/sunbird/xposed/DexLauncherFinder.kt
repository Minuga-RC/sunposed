package tools.sunbird.xposed

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/** Resolved Phoenix launcher method in Discord's DEX. */
data class LauncherTarget(
    val className: String,
    val methodName: String,
    val paramTypes: List<String>,
)

/**
 * Finds Discord's Phoenix launcher gate method directly in `base.apk`'s DEX files, without external
 * native dependencies.
 *
 * Primary strategy (mirrors `sunbird/crates/patcher/src/dex.rs`, handles 359+ and 360201+):
 *   Class `Lcom/discord/phoenix_launch/PhoenixLaunch;`, method taking
 *   `(Landroid/content/Context;)Z` or `(Landroid/content/ContextWrapper;)Z` whose bytecode loads the
 *   exact string `"phoenix"`.
 *
 * Fallback strategy (mirrors `morphe-patches` `LauncherPatch.kt`, handles older builds):
 *   Any method returning `Z` whose bytecode loads a string starting with
 *   `"Phoenix didn't stay up for "`.
 */
object DexLauncherFinder {

    private const val LAUNCHER_CLASS_DESC = "Lcom/discord/phoenix_launch/PhoenixLaunch;"
    private const val PHOENIX_ANCHOR = "phoenix"
    private const val LEGACY_ANCHOR_PREFIX = "Phoenix didn't stay up for "
    private val LAUNCHER_PARAM_DESCS = setOf(
        "Landroid/content/Context;",
        "Landroid/content/ContextWrapper;",
    )

    fun findInApk(apkFile: File): LauncherTarget? {
        ZipFile(apkFile).use { zip ->
            val dexEntries = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.endsWith(".dex") && '/' !in it.name }
                .sortedBy { it.name }
                .toList()

            // First pass: fast exact PhoenixLaunch lookup (mirrors sunbird dex.rs).
            for (entry in dexEntries) {
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                findPrimaryInDex(bytes)?.let { return it }
            }

            // Second pass: legacy crash-loop string anchor (mirrors morphe-patches LauncherPatch.kt).
            for (entry in dexEntries) {
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                findLegacyInDex(bytes)?.let { return it }
            }
        }
        return null
    }

    internal fun findPrimaryInDex(dexBytes: ByteArray): LauncherTarget? {
        val dex = DexReader.open(dexBytes) ?: return null
        val classTypeIdx = dex.findTypeIdx(LAUNCHER_CLASS_DESC)
        if (classTypeIdx < 0) return null
        val anchorStrIdx = dex.findStringIdx(PHOENIX_ANCHOR)
        if (anchorStrIdx < 0) return null

        val classDataOff = dex.findClassDataOff(classTypeIdx)
        if (classDataOff <= 0) return null

        val matches = mutableListOf<LauncherTarget>()
        dex.forEachClassMethod(classDataOff) { methodIdx, codeOff ->
            if (codeOff == 0) return@forEachClassMethod
            val proto = dex.readMethodProto(methodIdx) ?: return@forEachClassMethod
            if (proto.returnType != "Z") return@forEachClassMethod
            if (proto.paramTypes.size != 1 || proto.paramTypes[0] !in LAUNCHER_PARAM_DESCS) {
                return@forEachClassMethod
            }
            if (dex.codeLoadsString(codeOff) { it == anchorStrIdx }) {
                matches.add(
                    LauncherTarget(
                        className = descriptorToJavaName(LAUNCHER_CLASS_DESC),
                        methodName = dex.readMethodName(methodIdx),
                        paramTypes = proto.paramTypes.map(::descriptorToJavaName),
                    ),
                )
            }
        }
        return matches.singleOrNull()
    }

    internal fun findLegacyInDex(dexBytes: ByteArray): LauncherTarget? {
        val dex = DexReader.open(dexBytes) ?: return null
        val matchingStrings = HashSet<Int>()
        for (i in 0 until dex.stringIdsSize) {
            val s = dex.readString(i)
            if (s.startsWith(LEGACY_ANCHOR_PREFIX)) {
                matchingStrings.add(i)
            }
        }
        if (matchingStrings.isEmpty()) return null

        for (c in 0 until dex.classDefsSize) {
            val classDataOff = dex.classDefDataOff(c)
            if (classDataOff == 0) continue
            var found: LauncherTarget? = null
            dex.forEachClassMethod(classDataOff) { methodIdx, codeOff ->
                if (found != null || codeOff == 0) return@forEachClassMethod
                val proto = dex.readMethodProto(methodIdx) ?: return@forEachClassMethod
                if (proto.returnType != "Z") return@forEachClassMethod
                if (dex.codeLoadsString(codeOff) { it in matchingStrings }) {
                    val classDesc = dex.readMethodClassDescriptor(methodIdx)
                    found = LauncherTarget(
                        className = descriptorToJavaName(classDesc),
                        methodName = dex.readMethodName(methodIdx),
                        paramTypes = proto.paramTypes.map(::descriptorToJavaName),
                    )
                }
            }
            if (found != null) return found
        }
        return null
    }

    internal fun descriptorToJavaName(desc: String): String = when {
        desc.startsWith("L") && desc.endsWith(";") ->
            desc.substring(1, desc.length - 1).replace('/', '.')
        desc == "Z" -> "boolean"
        desc == "B" -> "byte"
        desc == "C" -> "char"
        desc == "S" -> "short"
        desc == "I" -> "int"
        desc == "J" -> "long"
        desc == "F" -> "float"
        desc == "D" -> "double"
        desc == "V" -> "void"
        desc.startsWith("[") -> desc.replace('/', '.')
        else -> desc
    }
}

private data class MethodProto(
    val returnType: String,
    val paramTypes: List<String>,
)

private class DexReader private constructor(
    private val bytes: ByteArray,
    private val buf: ByteBuffer,
    val stringIdsSize: Int,
    private val stringIdsOff: Int,
    private val typeIdsSize: Int,
    private val typeIdsOff: Int,
    private val protoIdsOff: Int,
    private val methodIdsOff: Int,
    val classDefsSize: Int,
    private val classDefsOff: Int,
) {

    fun readString(idx: Int): String {
        val dataOff = buf.getInt(stringIdsOff + idx * 4)
        var pos = dataOff
        // Skip UTF-16 length (ULEB128)
        while ((bytes[pos].toInt() and 0x80) != 0) pos++
        pos++
        return decodeMutf8(bytes, pos)
    }

    fun findStringIdx(target: String): Int {
        var lo = 0
        var hi = stringIdsSize - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = readString(mid).compareTo(target)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun readTypeDescriptor(typeIdx: Int): String {
        val descStrIdx = buf.getInt(typeIdsOff + typeIdx * 4)
        return readString(descStrIdx)
    }

    fun findTypeIdx(descriptor: String): Int {
        val strIdx = findStringIdx(descriptor)
        if (strIdx < 0) return -1
        var lo = 0
        var hi = typeIdsSize - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midStrIdx = buf.getInt(typeIdsOff + mid * 4)
            when {
                midStrIdx < strIdx -> lo = mid + 1
                midStrIdx > strIdx -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun classDefDataOff(classDefIdx: Int): Int =
        buf.getInt(classDefsOff + classDefIdx * 32 + 24)

    fun findClassDataOff(classTypeIdx: Int): Int {
        for (i in 0 until classDefsSize) {
            val entryOff = classDefsOff + i * 32
            if (buf.getInt(entryOff) == classTypeIdx) {
                return buf.getInt(entryOff + 24)
            }
        }
        return 0
    }

    fun readMethodName(methodIdx: Int): String {
        val nameStrIdx = buf.getInt(methodIdsOff + methodIdx * 8 + 4)
        return readString(nameStrIdx)
    }

    fun readMethodClassDescriptor(methodIdx: Int): String {
        val classIdx = buf.getShort(methodIdsOff + methodIdx * 8).toInt() and 0xFFFF
        return readTypeDescriptor(classIdx)
    }

    fun readMethodProto(methodIdx: Int): MethodProto? {
        val protoIdx = buf.getShort(methodIdsOff + methodIdx * 8 + 2).toInt() and 0xFFFF
        val protoOff = protoIdsOff + protoIdx * 12
        val returnTypeIdx = buf.getInt(protoOff + 4)
        val paramsOff = buf.getInt(protoOff + 8)
        val returnType = readTypeDescriptor(returnTypeIdx)
        val params = if (paramsOff == 0) {
            emptyList()
        } else {
            val count = buf.getInt(paramsOff)
            List(count) { i ->
                val typeIdx = buf.getShort(paramsOff + 4 + i * 2).toInt() and 0xFFFF
                readTypeDescriptor(typeIdx)
            }
        }
        return MethodProto(returnType, params)
    }

    inline fun forEachClassMethod(classDataOff: Int, action: (methodIdx: Int, codeOff: Int) -> Unit) {
        val cursor = IntArray(1) { classDataOff }
        val staticFields = readUleb128(cursor)
        val instanceFields = readUleb128(cursor)
        val directMethods = readUleb128(cursor)
        val virtualMethods = readUleb128(cursor)

        repeat(staticFields + instanceFields) {
            readUleb128(cursor) // field_idx_diff
            readUleb128(cursor) // access_flags
        }

        var methodIdx = 0
        repeat(directMethods) {
            methodIdx += readUleb128(cursor)
            readUleb128(cursor) // access_flags
            val codeOff = readUleb128(cursor)
            action(methodIdx, codeOff)
        }

        methodIdx = 0
        repeat(virtualMethods) {
            methodIdx += readUleb128(cursor)
            readUleb128(cursor) // access_flags
            val codeOff = readUleb128(cursor)
            action(methodIdx, codeOff)
        }
    }

    fun readUleb128(cursor: IntArray): Int {
        var result = 0
        var shift = 0
        var pos = cursor[0]
        while (true) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        cursor[0] = pos
        return result
    }

    inline fun codeLoadsString(codeOff: Int, predicate: (Int) -> Boolean): Boolean {
        val insnsSize = buf.getInt(codeOff + 12)
        val insnsStart = codeOff + 16
        var pc = 0
        while (pc < insnsSize) {
            val unit = buf.getShort(insnsStart + pc * 2).toInt() and 0xFFFF
            val opcode = unit and 0xFF
            if (opcode == 0x1A && pc + 1 < insnsSize) {
                val strIdx = buf.getShort(insnsStart + (pc + 1) * 2).toInt() and 0xFFFF
                if (predicate(strIdx)) return true
            } else if (opcode == 0x1B && pc + 2 < insnsSize) {
                val lo = buf.getShort(insnsStart + (pc + 1) * 2).toInt() and 0xFFFF
                val hi = buf.getShort(insnsStart + (pc + 2) * 2).toInt() and 0xFFFF
                val strIdx = lo or (hi shl 16)
                if (predicate(strIdx)) return true
            }
            val step = instructionWidth(unit, insnsStart, pc, insnsSize)
            if (step <= 0) break
            pc += step
        }
        return false
    }

    private fun instructionWidth(unit: Int, insnsStart: Int, pc: Int, insnsSize: Int): Int {
        val opcode = unit and 0xFF
        if (opcode == 0x00) {
            return when (unit) {
                0x0100 -> { // packed-switch-payload
                    if (pc + 1 >= insnsSize) return insnsSize - pc
                    val size = buf.getShort(insnsStart + (pc + 1) * 2).toInt() and 0xFFFF
                    4 + size * 2
                }
                0x0200 -> { // sparse-switch-payload
                    if (pc + 1 >= insnsSize) return insnsSize - pc
                    val size = buf.getShort(insnsStart + (pc + 1) * 2).toInt() and 0xFFFF
                    2 + size * 4
                }
                0x0300 -> { // fill-array-data-payload
                    if (pc + 3 >= insnsSize) return insnsSize - pc
                    val elemWidth = buf.getShort(insnsStart + (pc + 1) * 2).toInt() and 0xFFFF
                    val lo = buf.getShort(insnsStart + (pc + 2) * 2).toInt() and 0xFFFF
                    val hi = buf.getShort(insnsStart + (pc + 3) * 2).toInt() and 0xFFFF
                    val elemCount = (lo.toLong() or (hi.toLong() shl 16))
                    4 + ((elemWidth.toLong() * elemCount + 1L) / 2L).toInt()
                }
                else -> 1 // nop
            }
        }
        return OPCODE_WIDTHS[opcode]
    }

    companion object {
        // Length in 16-bit Dalvik code units for opcodes 0x00..0xFF.
        private val OPCODE_WIDTHS = IntArray(256) { op ->
            when (op) {
                0x00, 0x01, 0x04, 0x07,
                in 0x0A..0x12,
                0x1D, 0x1E, 0x21, 0x27, 0x28,
                in 0x3E..0x43,
                0x73, 0x79, 0x7A,
                in 0x7B..0x8F,
                in 0xB0..0xCF,
                in 0xE3..0xF9 -> 1

                0x02, 0x05, 0x08,
                0x13, 0x15, 0x16, 0x19, 0x1A, 0x1C, 0x1F, 0x20, 0x22, 0x23,
                0x29,
                in 0x2D..0x3D,
                in 0x44..0x6D,
                in 0x90..0xAF,
                in 0xD0..0xE2,
                0xFE, 0xFF -> 2

                0x03, 0x06, 0x09,
                0x14, 0x17, 0x1B,
                0x24, 0x25, 0x26, 0x2A, 0x2B, 0x2C,
                in 0x6E..0x72,
                in 0x74..0x78,
                0xFC, 0xFD -> 3

                0xFA, 0xFB -> 4
                0x18 -> 5
                else -> 1
            }
        }

        fun open(bytes: ByteArray): DexReader? {
            if (bytes.size < 0x70) return null
            if (bytes[0] != 'd'.code.toByte() || bytes[1] != 'e'.code.toByte() ||
                bytes[2] != 'x'.code.toByte() || bytes[3] != '\n'.code.toByte()
            ) {
                return null
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return DexReader(
                bytes = bytes,
                buf = buf,
                stringIdsSize = buf.getInt(0x38),
                stringIdsOff = buf.getInt(0x3C),
                typeIdsSize = buf.getInt(0x40),
                typeIdsOff = buf.getInt(0x44),
                protoIdsOff = buf.getInt(0x4C),
                methodIdsOff = buf.getInt(0x5C),
                classDefsSize = buf.getInt(0x60),
                classDefsOff = buf.getInt(0x64),
            )
        }

        private fun decodeMutf8(bytes: ByteArray, start: Int): String {
            val sb = StringBuilder()
            var i = start
            while (i < bytes.size) {
                val a = bytes[i++].toInt() and 0xFF
                if (a == 0) break
                when {
                    a < 0x80 -> sb.append(a.toChar())
                    (a and 0xE0) == 0xC0 -> {
                        val b = bytes[i++].toInt() and 0xFF
                        sb.append((((a and 0x1F) shl 6) or (b and 0x3F)).toChar())
                    }
                    (a and 0xF0) == 0xE0 -> {
                        val b = bytes[i++].toInt() and 0xFF
                        val c = bytes[i++].toInt() and 0xFF
                        sb.append((((a and 0x0F) shl 12) or ((b and 0x3F) shl 6) or (c and 0x3F)).toChar())
                    }
                    else -> sb.append('\uFFFD')
                }
            }
            return sb.toString()
        }
    }
}
