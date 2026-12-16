import com.lodview.core.RebuildGate;
import com.lodview.core.RecordStore;

/**
 * T13：只有 retryAt 的孤儿记录能被 orphanRetryKeys 找到（供淘汰并集回收）。
 */
public final class RecordOrphanCheck {

    public static void main(String[] args) {
        final RecordStore rs = new RecordStore();
        final long k = 123L;
        rs.setRetryAt(k, 100);
        require(rs.orphanRetryKeys().contains(k), "只有 retryAt 的记录应算孤儿");
        require(rs.size() == 1, "setRetryAt 会建记录");

        rs.setRetryAt(k, 0);
        require(!rs.orphanRetryKeys().contains(k), "retryAt 清零后不再是孤儿");

        rs.setRetryAt(k, 100);
        rs.markBuilt(k, 5);
        require(!rs.orphanRetryKeys().contains(k), "已建过的不算孤儿");
        rs.remove(k);
        rs.setRetryAt(k, 100);
        rs.markFailed(k, 5);
        require(!rs.orphanRetryKeys().contains(k), "失败过的不算孤儿");

        final long k2 = 456L;
        rs.setRetryAt(k2, 200);
        rs.orFillState(k2, 1);
        require(!rs.orphanRetryKeys().contains(k2), "有 fillState 的不算孤儿");

        final RecordStore empty = new RecordStore();
        require(empty.orphanRetryKeys().isEmpty(), "空表无孤儿");

        final RebuildGate gate = new RebuildGate();
        gate.records().setRetryAt(k, 100);
        require(gate.orphanRetryKeys().contains(k), "RebuildGate 转发孤儿键");
        System.out.println("RECORD ORPHAN CHECK: PASS");
    }

    private static void require(boolean ok, String msg) {
        if (!ok) {
            System.out.println("FAIL: " + msg);
            System.exit(1);
        }
    }

    private RecordOrphanCheck() {
    }
}
