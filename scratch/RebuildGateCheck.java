import com.lodview.core.RebuildGate;

/**
 * 重建闸门的离线检查：纯逻辑，不碰 GL / 线程。
 *
 * javac -cp build\classes -d scratch\out scratch\RebuildGateCheck.java
 * java -cp "scratch\out;build\classes" RebuildGateCheck
 */
public final class RebuildGateCheck {

    private static int checks;

    public static void main(String[] args) {
        final RebuildGate g = new RebuildGate();

        // 1. 新 tile 的任何版本都要提交
        check("unknown tile is stale", g.stale(1L, 5));
        // 2. 建好之后同版本不再提交
        g.markBuilt(1L, 5);
        check("built version not stale", !g.stale(1L, 5));
        check("hasBuilt", g.hasBuilt(1L));
        // 3. 数据版本变了要重建
        check("new version stale", g.stale(1L, 6));
        // 4. 失败版本不再提交，但下一个版本照常提交
        g.markFailed(1L, 7);
        check("failed version suppressed", !g.stale(1L, 7));
        check("next version after failure", g.stale(1L, 8));
        // 5. 失败后成功：以成功为准，失败记忆应被清掉
        g.markBuilt(1L, 7);
        check("success clears failure", !g.stale(1L, 7) && g.hasBuilt(1L));
        check("failed count after success", g.failedCount() == 0);
        // 6. forget 后重新可建
        g.forget(1L);
        check("forget allows rebuild", g.stale(1L, 7));
        check("forget drops built", !g.hasBuilt(1L));
        // 7. 空网格也算 built（否则空 tile 每帧都重建）
        g.markBuilt(2L, 3);
        check("empty tile counted as built", g.hasBuilt(2L) && !g.stale(2L, 3));
        // 8. builtKeys 可用于淘汰求并集
        check("builtKeys snapshot", g.builtKeys().contains(2L));
        // 9. clear 清空一切（换世界 / 改亮度）
        g.clear();
        check("clear resets", g.builtCount() == 0 && g.failedCount() == 0 && g.stale(2L, 3));

        System.out.println(checks + " checks");
        System.out.println("REBUILD GATE CHECK: PASS");
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            throw new IllegalStateException("FAIL: " + name);
        }
    }
}
