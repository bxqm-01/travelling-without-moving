package com.lodview.core;

/**
 * 每 tick 的工作预算（纯数据，不接线、不做 IO）。
 *
 * <p>单位必须明确，否则“三令牌桶”不可比：
 * <ul>
 *   <li>{@code fillTiles}：本 tick 允许<b>填充</b>多少 tile（1 tile = 1024 列）；</li>
 *   <li>{@code buildUnits}：本 tick 允许<b>提交</b>多少次构建（worker 任务数）；</li>
 *   <li>{@code uploadBytes}：本 tick 允许向 GL <b>上传</b>多少字节（按 {@code Mesh.data().remaining()} 计）。</li>
 * </ul>
 *
 * <p>M1-A 只提供单元与取用语义；真正的调用点（fillSome / submitRebuilds / drainMeshResults）
 * 在 M1-B 才接，且接线时保持“先取令牌、后做事、失败退还”。
 */
public final class WorkBudget {

    private int fillTiles;
    private int buildUnits;
    private long uploadBytes;

    public WorkBudget(int fillTiles, int buildUnits, long uploadBytes) {
        this.fillTiles = Math.max(0, fillTiles);
        this.buildUnits = Math.max(0, buildUnits);
        this.uploadBytes = Math.max(0L, uploadBytes);
    }

    /** 取 fill 配额，返回实际可用数量（不超过 want 与剩余）。 */
    public int takeFill(int want) {
        final int n = Math.min(Math.max(0, want), fillTiles);
        fillTiles -= n;
        return n;
    }

    /** 取 build 配额。 */
    public int takeBuild(int want) {
        final int n = Math.min(Math.max(0, want), buildUnits);
        buildUnits -= n;
        return n;
    }

    /** 取 upload 配额（字节），返回实际可用字节数。 */
    public long takeUpload(long want) {
        final long n = Math.min(Math.max(0L, want), uploadBytes);
        uploadBytes -= n;
        return n;
    }

    /** 退还 fill（例如 fillTile 实际没写任何列）。 */
    public void refundFill(int n) {
        if (n > 0) {
            fillTiles += n;
        }
    }

    /** 退还 build（例如快照为空，未提交）。 */
    public void refundBuild(int n) {
        if (n > 0) {
            buildUnits += n;
        }
    }

    /** 退还 upload 字节（例如上传失败）。 */
    public void refundUpload(long n) {
        if (n > 0) {
            uploadBytes += n;
        }
    }

    public int fillRemaining() {
        return fillTiles;
    }

    public int buildRemaining() {
        return buildUnits;
    }

    public long uploadRemaining() {
        return uploadBytes;
    }

    /** 最远层预留：从当前 build 配额里划走 reserve，剩下的给普通层；配额不足时返回 0。 */
    public int reserveBuild(int reserve) {
        final int n = Math.min(Math.max(0, reserve), buildUnits);
        buildUnits -= n;
        return n;
    }

    @Override
    public String toString() {
        return "WorkBudget{fill=" + fillTiles + ", build=" + buildUnits + ", upload=" + uploadBytes + "B}";
    }
}
