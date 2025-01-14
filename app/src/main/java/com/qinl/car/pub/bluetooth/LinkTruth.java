package com.qinl.car.pub.bluetooth;

/**
 * 界面链路三态判定 —— <b>ATT 层真证据优先，RSSI 只做「会话未启用」时的兜底</b>。
 *
 * <p>背景（3.20.82）：① 号环 / ③ 号曲线的判定链原来只吃 {@code targetRssi} /
 * 扫描 RSSI。可外设被 autoConnect 常连之后<b>不再发可连接广播</b>，连接态 RSSI
 * 又会被车机/控制器偶发拒绝（{@code onReadRemoteRssi status != 0}），于是
 * 「RSSI 断了」被界面读成「蓝牙断了」：环灰、曲线死，用户以为车钥匙坏了。</p>
 *
 * <p>本类把 {@link BleDirectSession} 的三条硬证据（{@code isLive()} /
 * {@code isConnected()} / 客户端是否已登记）折算成三态：</p>
 *
 * <pre>
 *   LIVE     已直连：ATT 已认证（isLive），可直发控车帧          → 绿
 *   STANDBY  待命：GATT 已连未认证 / 客户端已登记在白名单等车     → 琥珀
 *   DOWN     未连接：无活动客户端，或适配器关闭                   → 灰
 * </pre>
 *
 * <h3>三条铁律</h3>
 * <ol>
 *   <li><b>上升沿立即生效</b>：{@code isLive()} 变真当拍就 LIVE，不等去抖
 *       （用户走到车边，界面必须马上绿）。</li>
 *   <li><b>下落要去抖</b>：连续 {@link #FALL_SAMPLES} 拍无证据且距最后一次证据
 *       ≥ {@link #FALL_DEBOUNCE_MS}，才落到 DOWN —— GATT 回调抖动不许把环打成闪烁。</li>
 *   <li><b>只有 LIVE 才算 connected</b>：STANDBY 是「登记着、还没连上」，不能点亮
 *       「已连接」角标（否则控车走云端的错位会回来）。</li>
 * </ol>
 *
 * <p>纯 JDK、无 Android 依赖，供 {@code WebBridge.bleState()} 每次调用时同步求值。
 * 所有输入都是 volatile 读，<b>不做任何 IPC / getConnectionState</b>，非阻塞。</p>
 *
 * <p>★ 3.20.16 的教训：曾直接用 {@code isLive()} 当 connected，结果控车让路
 * （{@code pausedUntil}）与重连瞬间的 WAIT_RETRY 让它整段为假 ⇒ 角标/波形断口
 * 反而更多，整版回滚。所以这里<b>不是</b>把 isLive 直接当 connected：让路与
 * 「连上未认证」都落在 STANDBY，界面显示「待命」而不是「未连接」。</p>
 */
public final class LinkTruth {

    /** 下落去抖窗口：最后一次硬证据之后至少这么久，才允许翻 DOWN。 */
    public static final long FALL_DEBOUNCE_MS = 450L;

    /** 下落去抖样本数：连续这么多拍都没有证据，才允许翻 DOWN。 */
    public static final int FALL_SAMPLES = 2;

    public enum State {
        /** 已直连（ATT 已认证）。 */
        LIVE,
        /** 待命：GATT 已连未认证 / autoConnect 客户端已登记白名单。 */
        STANDBY,
        /** 未连接：没有活动客户端。 */
        DOWN
    }

    private State state = State.DOWN;
    private long lastEvidenceAt = 0L;
    private int missStreak = 0;

    public synchronized State state() {
        return state;
    }

    /**
     * 求值一拍。线程安全（synchronized）：{@code bleState()} 会在 JavaBridge 线程与
     * 主线程推送两条路上被调用，状态机本身必须是单点。
     *
     * @param now               当前时刻（ms）
     * @param adapterOn         系统蓝牙适配器是否打开；关着 = 物理上不可能连着 → 直接 DOWN
     * @param sessionEnabled    {@code BleDirectSession.isEnabled()}：会话是否被 start() 拉起。
     *                          为 false 时本类退回旧口径（{@code fallbackConnected}），
     *                          未绑定车机 / 只用广播的用户行为不变
     * @param live              {@code isLive()}：ATT 已认证
     * @param connected         {@code isConnected()}：GATT 已连（含服务发现 / 认证中）
     * @param clientRegistered  {@code hasClient()}：autoConnect 客户端是否已向控制器登记
     * @param yielding          {@code isYielding()}：是否在给外部签名链路让路
     * @param fallbackConnected 旧口径（广播 / 近场 + 1s 保持）的 connected
     */
    public synchronized State evaluate(long now,
                                       boolean adapterOn,
                                       boolean sessionEnabled,
                                       boolean live,
                                       boolean connected,
                                       boolean clientRegistered,
                                       boolean yielding,
                                       boolean fallbackConnected) {
        if (!adapterOn) {
            // 蓝牙被关：物理上不可能连着 —— 不走去抖，当拍灰。留着旧绿只会骗人。
            state = State.DOWN;
            missStreak = 0;
            lastEvidenceAt = 0L;
            return state;
        }

        final State target;
        if (!sessionEnabled) {
            // 会话没起来（未绑定 / 只用广播）：旧逻辑是唯一可用的证据，原样保留。
            target = fallbackConnected ? State.LIVE : State.DOWN;
        } else if (yielding) {
            // 让路给外部签名链路：客户端被主动销毁，但这是「暂时借出去」，不是断开。
            target = State.STANDBY;
        } else if (live) {
            target = State.LIVE;
        } else if (connected || clientRegistered) {
            // 已连未认证（DISCOVERING / AUTHING）或 autoConnect 白名单里等车。
            target = State.STANDBY;
        } else {
            target = State.DOWN;
        }

        if (target != State.DOWN) {
            state = target;
            lastEvidenceAt = now;
            missStreak = 0;
            return state;
        }

        // ── 下落：去抖。上升沿不经过这里（上面已立即返回）。──
        if (state == State.DOWN) {
            missStreak = 0;
            return state;
        }
        missStreak++;
        final boolean longEnough = lastEvidenceAt == 0L || now - lastEvidenceAt >= FALL_DEBOUNCE_MS;
        if (missStreak >= FALL_SAMPLES && longEnough) {
            state = State.DOWN;
            missStreak = 0;
        }
        return state;
    }

    /** 界面 {@code connected} 字段：只认 LIVE（STANDBY 不能点亮「已连接」角标）。 */
    public static boolean isConnected(State s) {
        return s == State.LIVE;
    }

    /** JS 侧用的稳定键：live / standby / down。 */
    public static String key(State s) {
        switch (s) {
            case LIVE: return "live";
            case STANDBY: return "standby";
            default: return "down";
        }
    }

    /** 环 / 状态行主文案。 */
    public static String text(State s) {
        switch (s) {
            case LIVE: return "已直连";
            case STANDBY: return "待命";
            default: return "未连接";
        }
    }

    /**
     * 副文案：把「待命」拆成用户能理解的两件事 —— 认证中 / 白名单里等车。
     * 灰色态也给出明确原因，避免截图发给售后又被读成「蓝牙坏了」。
     */
    public static String detail(State s, boolean yielding, boolean connected, boolean registered) {
        switch (s) {
            case LIVE:
                return "ATT 已认证，可直接收发控车帧";
            case STANDBY:
                if (yielding) return "让路中：签名链路正在使用连接";
                if (connected) return "GATT 已连上，认证中";
                if (registered) return "白名单已登记，等车出现";
                return "连接准备中";
            default:
                return "无活动客户端";
        }
    }

    /** 会话重启 / Activity 重建时复位，避免上一轮的 lastEvidenceAt 污染去抖。 */
    public synchronized void reset() {
        state = State.DOWN;
        lastEvidenceAt = 0L;
        missStreak = 0;
    }
}
