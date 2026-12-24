package com.mapsyncer.nbt;

import com.mapsyncer.util.Log;


import java.io.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * NBT读取器 - 零依赖实现
 *
 * <p>用于解析Minecraft NBT（Named Binary Tag）格式的二进制数据。
 * 所有数据采用大端序（Big-Endian）存储，符合Minecraft的NBT规范。</p>
 *
 * <p>安全限制：为防止恶意NBT数据导致内存溢出，对数组大小、列表长度和嵌套深度设有限制。
 * 如遇到超出限制的数据，请将日志信息汇报给开发者以便分析。</p>
 *
 * <p>使用示例：</p>
 * <pre>{@code
 * try (NbtReader reader = new NbtReader(inputStream)) {
 *     Tag.Compound root = reader.readDocument();
 *     // 处理NBT数据...
 * }
 * }</pre>
 *
 * @see Tag
 */
public class NbtReader implements AutoCloseable {

    private static final Log LOGGER = Log.getLogger(NbtReader.class);

    /**
     * 数组大小上限（ByteArray/IntArray/LongArray）
     *
     * <p>实际最大需求约 25,000（单区块所有section的block_states.data），
     * 此限制设为5倍 = 125,000，足够容纳正常数据。</p>
     */
    private static final int MAX_ARRAY_SIZE = 125_000;

    /**
     * 列表长度上限
     *
     * <p>原版 block palette 约 1000，大型模组包可能达到 10,000-20,000+，
     * 此限制设为 100,000，足够容纳极端 Mod 环境。</p>
     */
    private static final int MAX_LIST_SIZE = 100_000;

    /** 跳过未使用的 NBT 子树时的列表元素上限（仅用于跳过，不构造标签对象） */
    private static final int MAX_SKIP_LIST_SIZE = 10_000_000;

    /** 跳过未使用的 NBT 子树时的字节上限，防止异常数据无限读取 */
    private static final long MAX_SKIP_BYTES = 64L * 1024 * 1024;

    private static final int MAX_CONTAINER_DEPTH = 64;

    /** 数据输入流，用于读取二进制NBT数据 */
    private final DataInputStream in;

    /** 根 Compound 中允许直接跳过（不解析）的子标签名 */
    private final Set<String> skipRootTags;

    /**
     * 构造NBT读取器
     *
     * @param in 输入流，包含NBT格式的二进制数据
     */
    public NbtReader(InputStream in) {
        this(in, Set.of());
    }

    /**
     * 构造NBT读取器，并指定根 Compound 中直接跳过的子标签。
     *
     * <p>用于跳过区块里体积很大但转换器完全不使用的数据（如 PostProcessing
     * 光照后处理列表），避免触发列表长度限制或浪费内存。</p>
     *
     * @param in 输入流，包含NBT格式的二进制数据
     * @param skipRootTags 根 Compound 中读取时直接跳过的子标签名
     */
    public NbtReader(InputStream in, Set<String> skipRootTags) {
        this.in = new DataInputStream(in);
        this.skipRootTags = skipRootTags == null ? Set.of() : skipRootTags;
    }

    /**
     * 读取完整的NBT文档（根Compound）
     *
     * <p>读取整个NBT文档，返回根Compound标签。
     * NBT文档必须以Compound类型开头。</p>
     *
     * @return 根Compound标签
     * @throws IOException 如果读取失败或文档格式不正确
     */
    public Tag.Compound readDocument() throws IOException {
        byte type = in.readByte();
        if (type != Tag.TAG_COMPOUND) {
            throw new IOException("NBT文档必须以Compound开头，实际类型: " + type);
        }
        String name = in.readUTF();
        return readCompoundContent(name, 1);
    }

    /**
     * 读取单个Tag（包含类型和名称）
     *
     * <p>从输入流中读取一个完整的标签，包括类型标识、名称和数据内容。</p>
     *
     * @return 读取的Tag对象
     * @throws IOException 如果读取失败
     */
    public Tag readTag() throws IOException {
        byte type = in.readByte();
        if (type == Tag.TAG_END) {
            return new Tag.End();
        }
        String name = in.readUTF();
        return readPayload(type, name, 1);
    }

    /**
     * 读取Tag内容（不含类型和名称前缀）
     *
     * <p>根据给定的类型标识读取对应的数据内容。</p>
     *
     * @param type NBT类型标识
     * @param name 标签名称
     * @return 读取的Tag对象
     * @throws IOException 如果读取失败或类型未知
     */
    private Tag readPayload(byte type, String name, int depth) throws IOException {
        switch (type) {
            case Tag.TAG_END:
                return new Tag.End();
            case Tag.TAG_BYTE:
                return new Tag.Byte(name, in.readByte());
            case Tag.TAG_SHORT:
                return new Tag.Short(name, in.readShort());
            case Tag.TAG_INT:
                return new Tag.Int(name, in.readInt());
            case Tag.TAG_LONG:
                return new Tag.Long(name, in.readLong());
            case Tag.TAG_FLOAT:
                return new Tag.Float(name, in.readFloat());
            case Tag.TAG_DOUBLE:
                return new Tag.Double(name, in.readDouble());
            case Tag.TAG_BYTE_ARRAY:
                return readByteArray(name);
            case Tag.TAG_STRING:
                return new Tag.StringTag(name, in.readUTF());
            case Tag.TAG_LIST:
                return readListContent(name, depth);
            case Tag.TAG_COMPOUND:
                return readCompoundContent(name, depth);
            case Tag.TAG_INT_ARRAY:
                return readIntArray(name);
            case Tag.TAG_LONG_ARRAY:
                return readLongArray(name);
            default:
                throw new IOException("未知NBT类型: " + type);
        }
    }

    /**
     * 读取ByteArray类型标签
     *
     * @param name 标签名称
     * @return ByteArray标签对象
     * @throws IOException 如果读取失败或长度超限
     */
    private Tag.ByteArray readByteArray(String name) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new IOException("ByteArray长度不能为负: " + length);
        }
        if (length > MAX_ARRAY_SIZE) {
            LOGGER.warn("NBT size limit exceeded: ByteArray '{}' length={}, max={}. " +
                    "Please report this with the MCA file location for analysis.", name, length, MAX_ARRAY_SIZE);
            throw new IOException("ByteArray长度超限: " + length + " (最大 " + MAX_ARRAY_SIZE + ")");
        }
        byte[] data = new byte[length];
        in.readFully(data);
        return new Tag.ByteArray(name, data);
    }

    /**
     * 读取IntArray类型标签
     *
     * @param name 标签名称
     * @return IntArray标签对象
     * @throws IOException 如果读取失败或长度超限
     */
    private Tag.IntArray readIntArray(String name) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new IOException("IntArray长度不能为负: " + length);
        }
        if (length > MAX_ARRAY_SIZE) {
            LOGGER.warn("NBT size limit exceeded: IntArray '{}' length={}, max={}. " +
                    "Please report this with the MCA file location for analysis.", name, length, MAX_ARRAY_SIZE);
            throw new IOException("IntArray长度超限: " + length + " (最大 " + MAX_ARRAY_SIZE + ")");
        }
        int[] data = new int[length];
        for (int i = 0; i < length; i++) {
            data[i] = in.readInt();
        }
        return new Tag.IntArray(name, data);
    }

    /**
     * 读取LongArray类型标签
     *
     * @param name 标签名称
     * @return LongArray标签对象
     * @throws IOException 如果读取失败或长度超限
     */
    private Tag.LongArray readLongArray(String name) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new IOException("LongArray长度不能为负: " + length);
        }
        if (length > MAX_ARRAY_SIZE) {
            LOGGER.warn("NBT size limit exceeded: LongArray '{}' length={}, max={}. " +
                    "Please report this with the MCA file location for analysis.", name, length, MAX_ARRAY_SIZE);
            throw new IOException("LongArray长度超限: " + length + " (最大 " + MAX_ARRAY_SIZE + ")");
        }
        long[] data = new long[length];
        for (int i = 0; i < length; i++) {
            data[i] = in.readLong();
        }
        return new Tag.LongArray(name, data);
    }

    /**
     * 读取List类型标签内容
     *
     * <p>List中的所有元素必须是相同类型。元素没有名称，使用空字符串作为名称。</p>
     *
     * @param name 标签名称
     * @return ListTag标签对象
     * @throws IOException 如果读取失败或长度超限
     */
    private Tag.ListTag readListContent(String name, int depth) throws IOException {
        checkDepth(depth);
        byte elementType = in.readByte();
        int length = in.readInt();
        if (length < 0) {
            throw new IOException("List长度不能为负: " + length);
        }
        if (length > MAX_LIST_SIZE) {
            LOGGER.warn("NBT size limit exceeded: List '{}' length={}, max={}. " +
                    "Please report this with the MCA file location for analysis.", name, length, MAX_LIST_SIZE);
            throw new IOException("List长度超限: " + length + " (最大 " + MAX_LIST_SIZE + ")");
        }
        List<Tag> items = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            // List元素没有名称，传入空字符串
            items.add(readPayload(elementType, "", depth + 1));
        }
        return new Tag.ListTag(name, elementType, items);
    }

    /**
     * 读取Compound类型标签内容
     *
     * <p>Compound是一个键值对集合，以TAG_END作为结束标记。
     * 子标签按读取顺序保存。</p>
     *
     * <p>检查嵌套深度，防止无限递归。</p>
     *
     * @param name 标签名称
     * @return Compound标签对象
     * @throws IOException 如果读取失败或嵌套深度超限
     */
    private Tag.Compound readCompoundContent(String name, int depth) throws IOException {
        checkDepth(depth);
        Map<String, Tag> children = new LinkedHashMap<>();
        while (true) {
            byte type = in.readByte();
            if (type == Tag.TAG_END) {
                break;
            }
            String childName = in.readUTF();
            if (depth == 1 && skipRootTags.contains(childName)) {
                skipPayload(type, depth + 1);
                continue;
            }
            children.put(childName, readPayload(type, childName, depth + 1));
        }
        return new Tag.Compound(name, children);
    }

    /**
     * 跳过指定类型标签的内容（不创建标签对象），格式与 {@link #readPayload} 对称。
     */
    private void skipPayload(byte type, int depth) throws IOException {
        checkDepth(depth);
        switch (type) {
            case Tag.TAG_END:
                return;
            case Tag.TAG_BYTE:
                in.skipNBytes(1);
                return;
            case Tag.TAG_SHORT:
                in.skipNBytes(2);
                return;
            case Tag.TAG_INT:
                in.skipNBytes(4);
                return;
            case Tag.TAG_LONG:
                in.skipNBytes(8);
                return;
            case Tag.TAG_FLOAT:
                in.skipNBytes(4);
                return;
            case Tag.TAG_DOUBLE:
                in.skipNBytes(8);
                return;
            case Tag.TAG_BYTE_ARRAY: {
                int length = in.readInt();
                checkSkipCount(length, 1);
                in.skipNBytes(length);
                return;
            }
            case Tag.TAG_STRING:
                in.readUTF();
                return;
            case Tag.TAG_LIST: {
                byte elementType = in.readByte();
                int length = in.readInt();
                if (length < 0 || length > MAX_SKIP_LIST_SIZE) {
                    throw new IOException("跳过的List长度非法: " + length);
                }
                if (length == 0) {
                    return;
                }
                if (elementType == Tag.TAG_END) {
                    throw new IOException("List元素类型为TAG_End但长度不为0: " + length);
                }
                int fixedSize = fixedPayloadSize(elementType);
                if (fixedSize > 0) {
                    checkSkipCount(length, fixedSize);
                    in.skipNBytes((long) length * fixedSize);
                } else {
                    for (int i = 0; i < length; i++) {
                        skipPayload(elementType, depth + 1);
                    }
                }
                return;
            }
            case Tag.TAG_COMPOUND: {
                while (true) {
                    byte childType = in.readByte();
                    if (childType == Tag.TAG_END) {
                        return;
                    }
                    in.readUTF();
                    skipPayload(childType, depth + 1);
                }
            }
            case Tag.TAG_INT_ARRAY: {
                int length = in.readInt();
                checkSkipCount(length, 4);
                in.skipNBytes((long) length * 4);
                return;
            }
            case Tag.TAG_LONG_ARRAY: {
                int length = in.readInt();
                checkSkipCount(length, 8);
                in.skipNBytes((long) length * 8);
                return;
            }
            default:
                throw new IOException("未知NBT类型: " + type);
        }
    }

    private static void checkSkipCount(int count, long unitSize) throws IOException {
        if (count < 0 || (long) count * unitSize > MAX_SKIP_BYTES) {
            throw new IOException("跳过的NBT数据过大: count=" + count + ", unit=" + unitSize);
        }
    }

    private static int fixedPayloadSize(byte type) {
        switch (type) {
            case Tag.TAG_BYTE: return 1;
            case Tag.TAG_SHORT: return 2;
            case Tag.TAG_INT: return 4;
            case Tag.TAG_LONG: return 8;
            case Tag.TAG_FLOAT: return 4;
            case Tag.TAG_DOUBLE: return 8;
            default: return 0;
        }
    }

    private static void checkDepth(int depth) throws IOException {
        if (depth > MAX_CONTAINER_DEPTH) {
            throw new IOException("NBT nesting exceeds " + MAX_CONTAINER_DEPTH);
        }
    }

    /**
     * 关闭读取器并释放资源
     *
     * @throws IOException 如果关闭时发生I/O错误
     */
    @Override
    public void close() throws IOException {
        in.close();
    }
}
