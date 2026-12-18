package com.lodview.core;

/**
 * 真实存在的 JVM 隐藏开关（D）：只在日志里打印这张表，避免打印已经删掉的开关
 * （此前打印的 {@code lodview.layers}/{@code lodview.l4gen} 已不存在）。
 *
 * <p>每一项都必须有实际读取点：{@code lodview.l3off}、{@code lodview.l4off} 在
 * {@link LayerPlan}；{@code lodview.nomultidraw}、{@code lodview.noscissor} 在
 * {@code GlRenderBackend}/{@code LodCompositor}；{@code lodview.reconcile} 在 LodRuntime。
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

    public static final String[] ALL = {L3_OFF, L4_OFF, L5_OFF, L6_ON, L7_ON,
            NO_MULTIDRAW, NO_SCISSOR, RECONCILE, INK_OFF, FOG_OFF};

    private SwitchTable() {
    }
}
