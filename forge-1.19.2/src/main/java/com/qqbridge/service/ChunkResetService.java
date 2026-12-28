package com.qqbridge.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 区块删除（重置）服务：主世界，坐标用区块坐标（不是方块坐标）。
 * <p>
 * 原理：把该区块在 region 文件(.mca) 头部的偏移清空 —— 服务器下次读取该区块时
 * 认为"没有存档数据"，从而重新生成地形。
 * 为避免运行时 region 缓存冲突，删除动作登记到待删列表，统一在【服务器下次启动、
 * 世界加载前】执行（FMLServerAboutToStartEvent），执行后清空列表。
 */
public class ChunkResetService {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static class Pending {
        public int x;
        public int z;

        public Pending() {
        }

        public Pending(int x, int z) {
            this.x = x;
            this.z = z;
        }
    }

    /** 队列文件路径。 */
    public static Path queueFile(Path gameDir) {
        return gameDir.resolve("config").resolve("qqbridge-chunkdelete.json");
    }

    /** 主世界存档目录（读 server.properties 的 level-name，默认 world）。 */
    public static Path worldFolder(Path gameDir) {
        Path levelName = gameDir.resolve("server.properties");
        String name = "world";
        if (Files.exists(levelName)) {
            try {
                for (String line : Files.readAllLines(levelName, StandardCharsets.UTF_8)) {
                    String t = line.trim();
                    if (t.startsWith("level-name=")) {
                        String v = t.substring("level-name=".length()).trim();
                        if (!v.isEmpty()) {
                            name = v;
                        }
                    }
                }
            } catch (IOException e) {
                LOGGER.warn("[QQBridge] 读取 server.properties 失败: {}", e.toString());
            }
        }
        return gameDir.resolve(name);
    }

    /** region 文件路径。 */
    public static Path regionFile(Path gameDir, int chunkX, int chunkZ) {
        int rx = Math.floorDiv(chunkX, 32);
        int rz = Math.floorDiv(chunkZ, 32);
        return worldFolder(gameDir).resolve("region")
                .resolve(String.format("r.%d.%d.mca", rx, rz));
    }

    /** 读取待删列表。 */
    public static synchronized List<Pending> loadQueue(Path gameDir) {
        Path f = queueFile(gameDir);
        if (!Files.exists(f)) {
            return new ArrayList<>();
        }
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            List<Pending> list = GSON.fromJson(r, new TypeToken<List<Pending>>() {
            }.getType());
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 读取区块删除队列失败: {}", e.toString());
            return new ArrayList<>();
        }
    }

    /** 保存待删列表。 */
    public static synchronized void saveQueue(Path gameDir, List<Pending> list) {
        try {
            Path f = queueFile(gameDir);
            Path parent = f.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (Writer w = Files.newBufferedWriter(f, StandardCharsets.UTF_8)) {
                GSON.toJson(list, w);
            }
        } catch (IOException e) {
            LOGGER.warn("[QQBridge] 写入区块删除队列失败: {}", e.toString());
        }
    }

    /**
     * 在世界加载前执行待删列表（FMLServerAboutToStartEvent 调用）。
     *
     * @return 成功删除的区块数
     */
    public static synchronized int applyPending(Path gameDir) {
        List<Pending> list = loadQueue(gameDir);
        if (list.isEmpty()) {
            return 0;
        }
        int done = 0;
        for (Pending p : list) {
            try {
                boolean ok = zeroChunk(regionFile(gameDir, p.x, p.z), p.x, p.z);
                if (ok) {
                    done++;
                    LOGGER.info("[QQBridge] 已删除区块存档 ({},{})", p.x, p.z);
                } else {
                    LOGGER.info("[QQBridge] 区块 ({},{}) 无存档数据，跳过", p.x, p.z);
                    done++; // 无数据也算处理完成
                }
            } catch (Exception e) {
                LOGGER.error("[QQBridge] 删除区块 ({},{}) 失败: {}", p.x, p.z, e.toString());
            }
        }
        saveQueue(gameDir, new ArrayList<>());
        return done;
    }

    /**
     * 清零 .mca 文件中指定区块的偏移表（4 字节）与时间戳（4 字节）。
     *
     * @return true 表示文件存在且处理过；false 表示没有该 region 文件。
     */
    private static boolean zeroChunk(Path region, int chunkX, int chunkZ) throws IOException {
        if (!Files.exists(region)) {
            return false;
        }
        int localX = Math.floorMod(chunkX, 32);
        int localZ = Math.floorMod(chunkZ, 32);
        int index = localZ * 32 + localX;
        try (RandomAccessFile raf = new RandomAccessFile(region.toFile(), "rw")) {
            if (raf.length() < 8192) {
                return true; // 空 region
            }
            // 偏移表（前 4096 字节）
            raf.seek(index * 4L);
            raf.write(new byte[]{0, 0, 0, 0});
            // 时间戳表（4096~8191）
            raf.seek(8192L + index * 4L);
            raf.write(new byte[]{0, 0, 0, 0});
        }
        return true;
    }
}
