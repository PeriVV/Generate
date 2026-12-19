package com.casc.unittestagent.model;

/** Test design techniques, independent of scenario kinds and Mock policies. */
public enum TestStrategy {
    EQUIVALENCE_PARTITIONING("等价类", "根据已知约束选择有效与无效输入代表"),
    BOUNDARY_VALUE("边界值", "覆盖可推导阈值的下方、临界点和上方"),
    BRANCH_COVERAGE("分支覆盖", "为可求解条件分别规划成立和不成立路径"),
    EXCEPTION_PATHS("异常路径", "根据真实 throw 分支及前置条件规划异常测试");

    private final String label;
    private final String description;
    TestStrategy(String label, String description) { this.label = label; this.description = description; }
    public String getLabel() { return label; }
    public String getDescription() { return description; }
}
