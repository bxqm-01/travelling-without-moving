/** D：开关表与源码读取点一致性（纯文本扫描，不依赖 Minecraft）。 */
public final class SwitchCheck {

    public static void main(String[] args) throws Exception {
        int checks = 0;
        final String src = "src/main/java";
        final String layerPlan = read(src + "/com/lodview/core/LayerPlan.java");
        check("LayerPlan reads l3off", layerPlan.contains("lodview.l3off"), "l3off 无读取点");
        check("LayerPlan reads l4off", layerPlan.contains("lodview.l4off"), "l4off 无读取点");
        check("LayerPlan reads l5off", layerPlan.contains("lodview.l5off"), "l5off 无读取点");
        checks += 3;
        final String backend = read(src + "/com/lodview/render/GlRenderBackend.java");
        check("GlRenderBackend reads nomultidraw", backend.contains("lodview.nomultidraw"), "nomultidraw 无读取点");
        final String compositor = read(src + "/com/lodview/client/LodCompositor.java");
        check("LodCompositor reads noscissor", compositor.contains("lodview.noscissor"), "noscissor 无读取点");
        checks += 2;
        final String runtime = read(src + "/com/lodview/render/LodRuntime.java");
        check("LodRuntime reads reconcile", runtime.contains("lodview.reconcile"), "reconcile 无读取点");
        check("LodRuntime uses SwitchTable", runtime.contains("SwitchTable.ALL"), "logSwitches 未用开关表");
        checks += 2;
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
