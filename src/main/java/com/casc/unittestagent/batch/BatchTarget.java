package com.casc.unittestagent.batch;

import java.util.Objects;

/** Source identity is frozen when the human chooses the batch, including unsaved editor text. */
public record BatchTarget(String id, String sourcePath, String methodSignature, String sourceHash, String displayName) {
    public BatchTarget {
        for (String value : new String[]{id, sourcePath, methodSignature, sourceHash, displayName})
            if (Objects.requireNonNull(value).isBlank()) throw new IllegalArgumentException("批量目标信息不能为空。");
    }
}
