/** D：开关表与源码读取点一致性（纯文本扫描，不依赖 Minecraft）。 */
public final class SwitchCheck {

    public static void main(String[] args) throws Exception {
        int checks = 0;
        final String src = "src/main/java";
        final String table = read(src + "/com/lodview/core/SwitchTable.java");
        for (String key : new String[] {"lodview.l3off", "lodview.l4off", "lodview.l5off",
                "lodview.l6", "lodview.l7", "lodview.nomultidraw", "lodview.noscissor",
                "lodview.reconcile", "lodview.inkoff", "lodview.fogoff", "lodview.mistoff",
                "lodview.irisbgoff", "lodview.debuglog"}) {
            check("SwitchTable declares " + key, table.contains("\"" + key + "\""), "开关表缺少 " + key);
        }
        checks += 13;
        check("SwitchTable is sole property reader", table.contains("Boolean.getBoolean"), "开关表未读取系统属性");
        final String layerPlan = read(src + "/com/lodview/core/LayerPlan.java");
        check("LayerPlan uses SwitchTable l3", layerPlan.contains("SwitchTable.l3Enabled"), "l3off 无读取点");
        check("LayerPlan uses SwitchTable l4", layerPlan.contains("SwitchTable.l4Enabled"), "l4off 无读取点");
        check("LayerPlan uses SwitchTable l5", layerPlan.contains("SwitchTable.l5Enabled"), "l5off 无读取点");
        check("LayerPlan uses SwitchTable l6/l7", layerPlan.contains("SwitchTable.l6Enabled")
                && layerPlan.contains("SwitchTable.l7Enabled"), "l6/l7 无读取点");
        checks += 4;
        final String fog = read(src + "/com/lodview/core/FogCurve.java");
        check("FogCurve uses SwitchTable", fog.contains("SwitchTable.fog()"), "fogoff 无读取点");
        final String ink = read(src + "/com/lodview/core/InkPolicy.java");
        check("InkPolicy uses SwitchTable", ink.contains("SwitchTable.ink()"), "inkoff 无读取点");
        checks += 2;
        final String backend = read(src + "/com/lodview/render/GlRenderBackend.java");
        check("GlRenderBackend uses SwitchTable", backend.contains("SwitchTable.multiDraw()"), "nomultidraw 无读取点");
        check("GlRenderBackend uses SwitchTable mist", backend.contains("SwitchTable.mist()"), "mistoff 无读取点");
        final String renderTargets = read(src + "/com/lodview/client/LodRenderTargets.java");
        check("LodRenderTargets uses SwitchTable", renderTargets.contains("SwitchTable.scissor()"), "noscissor 无读取点");
        checks += 3;
        final String runtime = read(src + "/com/lodview/render/LodRuntime.java");
        check("LodRuntime uses SwitchTable reconcile", runtime.contains("SwitchTable.reconcileAct()"), "reconcile 无读取点");
        check("LodRuntime uses SwitchTable", runtime.contains("SwitchTable.ALL"), "logSwitches 未用开关表");
        check("LodRuntime uses SwitchTable debuglog", runtime.contains("SwitchTable.debugLog()"), "debuglog 无读取点");
        final String iris = read(src + "/com/lodview/client/IrisCompat.java");
        check("IrisCompat uses SwitchTable irisbgoff", iris.contains("SwitchTable.irisBg()"), "irisbgoff 无读取点");
        checks += 4;
        for (String path : new String[] {
                "/com/lodview/core/LayerPlan.java", "/com/lodview/core/FogCurve.java",
                "/com/lodview/core/InkPolicy.java", "/com/lodview/render/GlRenderBackend.java",
                "/com/lodview/client/LodCompositor.java", "/com/lodview/render/LodRuntime.java"}) {
            check("no direct property read in " + path, !read(src + path).contains("Boolean.getBoolean"),
                    "仍有直接属性读取");
        }
        checks += 6;
        // 已删除的开关不应出现在源码
        check("no lodview.layers property", !runtime.contains("\"lodview.layers\""), "废弃 layers 开关残留");
        check("no lodview.l4gen property", !runtime.contains("\"lodview.l4gen\""), "废弃 l4gen 开关残留");
        checks += 2;
        System.out.println("SwitchCheck: checks=" + checks + " PASS");
    }

    private static String read(String path) throws Exception {
        return new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(path)),
                java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void check(String what, boolean ok, String why) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what + " — " + why);
        }
    }
}
