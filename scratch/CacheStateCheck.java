import com.lodview.core.CacheRequestTable;

/** 离线检查：磁盘缓存请求状态机（A1）。 */
public final class CacheStateCheck {

    private static int checks = 0;

    private static void ok(boolean cond, String what) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL " + what);
        }
    }

    public static void main(String[] args) {
        final CacheRequestTable t = new CacheRequestTable();
        final long k = 0x1234L;
        final long g1 = t.begin(k);
        ok(g1 > 0, "begin started");
        ok(t.isCurrent(k, g1), "current after begin");
        ok(t.begin(k) == 0, "duplicate begin rejected");
        ok(t.requestedSize() == 1, "requested size 1");
        ok(t.finish(k, g1), "finish current");
        ok(!t.isCurrent(k, g1), "not current after finish");
        ok(t.begin(k) == 0, "tried blocks re-request");
        t.release(k);
        final long g2 = t.begin(k);
        ok(g2 > g1, "new gen after release");
        ok(t.isCurrent(k, g2), "g2 current");
        ok(!t.finish(k, g1), "stale finish rejected");
        ok(t.isCurrent(k, g2), "stale finish must not clear g2");
        ok(!t.fail(k, g1), "stale fail rejected");
        ok(t.isCurrent(k, g2), "stale fail must not clear g2");
        // 第二次请求：第一次 IO 失败允许重试
        ok(t.fail(k, g2), "fail g2 current");
        ok(!t.isCurrent(k, g2), "g2 cleared after fail");
        final long g3 = t.begin(k);
        ok(g3 > 0, "first failure allows retry");
        ok(t.fail(k, g3), "fail g3 current");
        ok(t.begin(k) == 0, "second failure blocks retry");
        // missing/bad file path: finish keeps tried
        final long k2 = 0x2345L;
        final long m1 = t.begin(k2);
        ok(m1 > 0, "begin k2");
        ok(t.finish(k2, m1), "finish k2 (missing/bad)");
        ok(t.begin(k2) == 0, "missing/bad keeps tried");
        t.release(k2);
        ok(t.begin(k2) > 0, "release after missing allows retry");
        // clear invalidates in-flight
        final long k3 = 0x3456L;
        final long c1 = t.begin(k3);
        t.clear();
        ok(!t.isCurrent(k3, c1), "clear invalidates in-flight");
        ok(t.begin(k3) > 0, "clear resets tried");
        System.out.println("checks=" + checks + " CACHE STATE CHECK: PASS");
    }
}
