package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import com.qqbridge.config.PlayerWallet;
import com.qqbridge.onebot.OneBotClient;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 红包：预先生成金额（微信式拼手气），固定 60 分钟有效。
 * <p>
 * 与旧版区别：
 * <ul>
 *   <li>开红包时就把每份金额随机分好，谁抢都不影响每份数额；</li>
 *   <li>同一群可以同时存在多个未抢完的红包（不限"上一轮必须抢完"）；</li>
 *   <li>一个人对同一个红包只能抢一次；/抢 会把他能抢的所有红包一次抢完。</li>
 * </ul>
 */
public final class RedPacketService {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** 红包有效期：固定 60 分钟 */
    public static final long TTL_MS = 60L * 60L * 1000L;
    public static final int MAX_COUNT = 50;
    public static final int MAX_TOTAL = 100000;
    /** 同一群最多同时存在多少个红包（防刷） */
    public static final int MAX_ACTIVE_PER_GROUP = 10;

    private static final class Packet {
        final long owner;
        final long groupId;
        final int total;
        final int count;
        final long expiresAt;
        /** 预先生成的每份金额 */
        final List<Integer> amounts;
        /** 已被谁抢走（下标 → 金额） */
        final Map<Long, Integer> got = new LinkedHashMap<>();
        int cursor = 0;

        Packet(long owner, long groupId, int total, List<Integer> amounts) {
            this.owner = owner;
            this.groupId = groupId;
            this.total = total;
            this.count = amounts.size();
            this.amounts = amounts;
            this.expiresAt = System.currentTimeMillis() + TTL_MS;
        }

        int remainingCoins() {
            int sum = 0;
            for (int i = cursor; i < amounts.size(); i++) {
                sum += amounts.get(i);
            }
            return sum;
        }

        int remainingCount() {
            return amounts.size() - cursor;
        }
    }

    private final PlayerWallet wallet;
    private final Supplier<ModConfig> cfgSupplier;
    private final Supplier<OneBotClient> clientSupplier;
    /** 群 → 该群所有未抢完的红包 */
    private final Map<Long, List<Packet>> byGroup = new ConcurrentHashMap<>();

    public RedPacketService(PlayerWallet wallet, Supplier<ModConfig> cfg, Supplier<OneBotClient> client) {
        this.wallet = wallet;
        this.cfgSupplier = cfg;
        this.clientSupplier = client;
    }

    /** /发红包 金额 个数 */
    public synchronized String create(long groupId, long qq, String totalStr, String countStr) {
        int total;
        int count;
        try {
            total = (int) Math.round(Double.parseDouble(totalStr.trim().replace(",", "")));
            count = Integer.parseInt(countStr.trim());
        } catch (Exception e) {
            return "格式：/发红包 金额 个数";
        }
        if (total < count) {
            return "金额不能少于个数（每人至少 1 币）。";
        }
        if (total < 10) {
            return "红包金额至少 10 币。";
        }
        if (total > MAX_TOTAL) {
            return "单个红包最多 " + MAX_TOTAL + " 币。";
        }
        if (count < 1 || count > MAX_COUNT) {
            return "红包个数要在 1~" + MAX_COUNT + " 之间。";
        }
        List<Packet> list = byGroup.computeIfAbsent(groupId, k -> new ArrayList<>());
        prune(list);
        if (list.size() >= MAX_ACTIVE_PER_GROUP) {
            return "本群同时存在的红包太多了（" + MAX_ACTIVE_PER_GROUP + " 个），等它们抢完或过期再发。";
        }
        if (!wallet.spend(qq, total)) {
            return "余额不足，当前 " + wallet.coins(qq) + " 币。";
        }
        List<Integer> amounts = split(total, count);
        list.add(new Packet(qq, groupId, total, amounts));
        return "【红包】" + qq + " 发了 " + total + " 币 / " + count + " 个，60 分钟内有效，发「/抢」拼手气！";
    }

    /** 预先生成金额：二倍均值法，每人至少 1 币，总和 = total */
    private static List<Integer> split(int total, int count) {
        List<Integer> out = new ArrayList<>(count);
        int remain = total;
        int left = count;
        for (int i = 0; i < count - 1; i++) {
            int max = Math.min(remain - (left - 1), Math.max(1, (remain / left) * 2));
            int amt = ThreadLocalRandom.current().nextInt(1, max + 1);
            out.add(amt);
            remain -= amt;
            left--;
        }
        out.add(remain);
        return out;
    }

    /**
     * /抢：把这个人在本群能抢的红包全部抢掉。
     * 回复格式：
     * <pre>
     * 你抢到：123456 的 8 硬币、789012 的 15 硬币
     * 你已经抢过：345678 的红包
     * </pre>
     */
    public synchronized String grab(long groupId, long qq) {
        List<Packet> list = byGroup.get(groupId);
        if (list == null || list.isEmpty()) {
            return "本群现在没有红包。";
        }
        long now = System.currentTimeMillis();
        List<String> won = new ArrayList<>();
        List<Long> already = new ArrayList<>();
        List<Packet> finished = new ArrayList<>();

        for (Packet p : new ArrayList<>(list)) {
            if (now >= p.expiresAt) {
                continue;
            }
            if (p.got.containsKey(qq)) {
                already.add(p.owner);
                continue;
            }
            if (p.cursor >= p.amounts.size()) {
                continue;
            }
            int amount = p.amounts.get(p.cursor++);
            p.got.put(qq, amount);
            wallet.add(qq, amount);
            won.add("恭喜抢到 " + displayName(groupId, p.owner) + " 的红包 " + amount + " 硬币");
            if (p.cursor >= p.amounts.size()) {
                finished.add(p);
            }
        }

        prune(list);
        if (list.isEmpty()) {
            byGroup.remove(groupId);
        }

        // 抢完的红包单独发一条总览
        OneBotClient client = clientSupplier.get();
        for (Packet p : finished) {
            StringBuilder sb = new StringBuilder("【红包已抢完】").append(displayName(groupId, p.owner))
                    .append(" 的 ").append(p.total).append(" 币 / ").append(p.count).append(" 个\n");
            int idx = 1;
            for (Map.Entry<Long, Integer> en : p.got.entrySet()) {
                sb.append(idx++).append(". ").append(displayName(groupId, en.getKey()))
                        .append(" 抢到 ").append(en.getValue()).append(" 硬币\n");
            }
            sb.setLength(sb.length() - 1);
            if (client != null) {
                try {
                    client.sendGroupMessage(groupId, sb.toString());
                } catch (Throwable ignored) {
                }
            }
        }

        if (won.isEmpty()) {
            if (already.isEmpty()) {
                return "本群现在没有你能抢的红包。";
            }
            return "你已经抢过 " + joinOwners(groupId, already) + " 的红包";
        }
        StringBuilder sb = new StringBuilder(String.join("\n", won));
        if (!already.isEmpty()) {
            sb.append('\n').append("你已经抢过 ").append(joinOwners(groupId, already)).append(" 的红包");
        }
        return sb.toString();
    }
    private String displayName(long groupId, long userId) {
        OneBotClient client = clientSupplier.get();
        if (client == null) {
            return String.valueOf(userId);
        }
        try {
            String n = client.groupMemberName(groupId, userId);
            return (n == null || n.isBlank()) ? String.valueOf(userId) : n;
        } catch (Throwable t) {
            return String.valueOf(userId);
        }
    }

    private String joinOwners(long groupId, List<Long> owners) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < owners.size(); i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(displayName(groupId, owners.get(i)));
        }
        return sb.toString();
    }

    /** 清掉已抢完/过期的（过期的不走这里，走 tick 退款） */
    private void prune(List<Packet> list) {
        list.removeIf(p -> p.cursor >= p.amounts.size());
    }

    /** 每秒调用：处理过期退回。 */
    public synchronized void tick(long now) {
        OneBotClient client = clientSupplier.get();
        List<Long> emptyGroups = new ArrayList<>();
        for (Map.Entry<Long, List<Packet>> en : byGroup.entrySet()) {
            long groupId = en.getKey();
            List<Packet> list = en.getValue();
            List<Packet> expired = new ArrayList<>();
            for (Packet p : list) {
                if (now >= p.expiresAt) {
                    expired.add(p);
                }
            }
            for (Packet p : expired) {
                list.remove(p);
                int refund = p.remainingCoins();
                if (refund > 0) {
                    wallet.add(p.owner, refund);
                }
                String text = "【红包到期】" + displayName(groupId, p.owner) + " 的红包还有 " + refund + " 币没抢完，已退回";
                LOGGER.info("[QQBridge] 红包过期 group={} owner={} refund={}", groupId, p.owner, refund);
                if (client != null) {
                    try {
                        client.sendGroupMessage(groupId, text);
                    } catch (Exception ignored) {
                    }
                }
            }
            if (list.isEmpty()) {
                emptyGroups.add(groupId);
            }
        }
        for (Long g : emptyGroups) {
            byGroup.remove(g);
        }
    }

    /** 关服时把没抢完的全退回。 */
    public synchronized void refundAll() {
        for (List<Packet> list : byGroup.values()) {
            for (Packet p : list) {
                int refund = p.remainingCoins();
                if (refund > 0) {
                    wallet.add(p.owner, refund);
                }
            }
        }
        byGroup.clear();
    }

    public synchronized List<String> describeActive() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<Long, List<Packet>> en : byGroup.entrySet()) {
            for (Packet p : en.getValue()) {
                out.add("群 " + en.getKey() + "：发起人 " + p.owner + "，剩 " + p.remainingCoins()
                        + " 币 / " + p.remainingCount() + " 个");
            }
        }
        return out;
    }
}
