package com.lodview.core;

/**
 * 真实存在的 JVM 隐藏开关（D）：只在日志里打印这张表，避免打印已经删掉的开关
 * （此前打印的 {@code lodview.layers}/{@code lodview.l4gen} 已不存在）。
 *
 * <p>每一项都必须有实际读取点：{@code lodview.l3off}、{@code lodview.l4off} 在
 * {@link LayerPlan}；{@code lodview.nomultidraw}、{@code lodview.noscissor} 在
 * {@code GlRenderBackend}/{@code LodCompositor}；{@code lodview.reconcile} 在 LodRuntime。
 * {@code lodview.mistoff} 在 {@code GlRenderBackend}（水汽高度雾总开关）。
 */
public final class SwitchTable {

    public static final String L3_OFF = "lodview.l3off";
    public static final String L4_OFF = "lodview.l4off";
    public static final String L5_OFF = "lodview.l5off";
    public static final String L6_ON = "lodview.l6";
    public static final String L7_ON = "lodview.l7";
    public static final String NO_MULTIDRAW = "lodview.nomultidraw";
    public static final String NO_SCISSOR = "lodview.noscissor";
    public static final String RECONCILE = "lodview.reconcile";
    public static final String INK_OFF = "lodview.inkoff";
    public static final String FOG_OFF = "lodview.fogoff";
    public static final String MIST_OFF = "lodview.mistoff";
    /** 光影下不尝试背景叠加探针：开光影时直接退让（不画 LOD）。 */
    public static final String IRIS_BG_OFF = "lodview.irisbgoff";
    /** 允许在 F3 未打开时也输出周期性诊断日志（默认只随 F3 或本开关输出）。 */
    public static final String DEBUG_LOG = "lodview.debuglog";

    public static final String[] ALL = {L3_OFF, L4_OFF, L5_OFF, L6_ON, L7_ON,
            NO_MULTIDRAW, NO_SCISSOR, RECONCILE, INK_OFF, FOG_OFF, MIST_OFF, IRIS_BG_OFF, DEBUG_LOG};

    private SwitchTable() {
    }

    /** 唯一读取入口：所有隐藏开关都由这里读系统属性。 */
    public static boolean isOn(String key) {
        return Boolean.getBoolean(key);
    }

    public static boolean l3Enabled() {
        return !isOn(L3_OFF);
    }

    public static boolean l4Enabled() {
        return !isOn(L4_OFF);
    }

    public static boolean l5Enabled() {
        return !isOn(L5_OFF);
    }

    public static boolean l6Enabled() {
        return isOn(L6_ON);
    }

    public static boolean l7Enabled() {
        return isOn(L7_ON);
    }

    public static boolean multiDraw() {
        return !isOn(NO_MULTIDRAW);
    }

    public static boolean scissor() {
        return !isOn(NO_SCISSOR);
    }

    public static boolean reconcileAct() {
        return isOn(RECONCILE);
    }

    public static boolean ink() {
        return !isOn(INK_OFF);
    }

    public static boolean fog() {
        return !isOn(FOG_OFF);
    }

    public static boolean mist() {
        return !isOn(MIST_OFF);
    }

    /** 默认开；开光影时用 Iris 背景叠加探针，设为 true 则退回“光影下不画 LOD”。 */
    public static boolean irisBg() {
        return !isOn(IRIS_BG_OFF);
    }

    public static boolean debugLog() {
        return isOn(DEBUG_LOG);
    }
}
