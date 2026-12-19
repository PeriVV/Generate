package com.casc.unittestagent.batch;

/** TEST_PASSED proves full JUnit for this version; VERIFIED additionally proves measured coverage targets. */
public enum BatchItemStatus {
    QUEUED("等待"), RUNNING("自动执行中"), COMPILED("仅编译通过"), TEST_PASSED("JUnit 通过"),
    VERIFIED("测试覆盖达标"), BELOW_TARGET("覆盖率未达标"), NEEDS_REVIEW("需人工处理"),
    FAILED("生成失败"), STALE("源码已失效"), CANCELLED("已取消");

    private final String label;

    BatchItemStatus(String label) { this.label = label; }

    public String label() { return label; }

    public boolean canRetry() { return this != QUEUED && this != RUNNING && this != STALE; }
}
