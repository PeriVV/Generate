package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/** Compiles current production source and starts JUnit with an inert probe, before any model request. */
public final class EnvironmentPreflightService {
    private static final Map<Object, LinkedHashMap<String, CandidateEvidence>> VERIFIED = new WeakHashMap<>();
    private final TestSandboxCompiler compiler;
    private final JacocoCoverageExecutor executor;
    public EnvironmentPreflightService(TestSandboxCompiler compiler, JacocoCoverageExecutor executor) {
        this.compiler = compiler; this.executor = executor;
    }
    public ValidationResult verify(ProjectTestEnvironment environment, String targetClass,
            CoverageConfig config, BooleanSupplier cancelled) {
        var validation = ValidationResult.status(ValidationStatus.ENVIRONMENT_ERROR);
        if (!environment.isUsable()) { validation.setDiagnostics(new ArrayList<>(environment.getDiagnostics())); return validation; }
        var environmentProof = CandidateEvidenceFactory.capture(environment, "");
        String key = targetClass + ":" + environmentProof.identity();
        synchronized (VERIFIED) {
            var cache = VERIFIED.get(environment.getProject());
            var proof = cache == null ? null : cache.get(key);
            if (proof != null && CandidateEvidenceFactory.isCurrent(environment.getProject(), proof))
                return ValidationResult.status(ValidationStatus.NOT_RUN);
        }
        String name = "UnitMindEnvironmentProbe_" + CodeFingerprint.sha256(environment.getSourceText()).substring(0, 12);
        String pkg = environment.getSourcePackage();
        String code = (pkg.isBlank() ? "" : "package " + pkg + ";\n")
                + "public class " + name + " { @org.junit.jupiter.api.Test public void runnerStarts() {} }";
        var probe = new GeneratedTestFile(); probe.setPackageName(pkg); probe.setClassName(name);
        probe.setFileName(name + ".java"); probe.setContent(code);
        try (var artifact = compiler.compile(environment, probe, code, targetClass, cancelled)) {
            validation.setDiagnostics(new ArrayList<>(artifact.getDiagnostics()));
            if (!artifact.isSuccessful()) return validation;
            var probeConfig = config.copy(); probeConfig.setExecutionTimeoutSeconds(Math.min(30, config.getExecutionTimeoutSeconds()));
            var run = executor.executeTestsOnly(artifact, probeConfig, cancelled);
            com.casc.unittestagent.util.OperationContext.capture(cancelled).checkCancelled();
            var execution = run.getSnapshot().getExecution();
            if (!execution.isFullySuccessful() || execution.getFound() != 1 || execution.getSucceeded() != 1) {
                validation.getDiagnostics().add(new CompileDiagnostic("ERROR", "RUNTIME_CONFIGURATION_UNAVAILABLE",
                        "环境探针未通过：" + run.getSnapshot().getMessage() + "。请检查项目运行配置。",
                        -1, -1, "", false, "ENVIRONMENT", ""));
                return validation;
            }
            // The probe is never returned as a candidate's compilation/execution proof.
            if (CandidateEvidenceFactory.isCurrent(environment.getProject(), environmentProof)) synchronized (VERIFIED) {
                var cache = VERIFIED.computeIfAbsent(environment.getProject(), ignored -> new LinkedHashMap<>());
                cache.put(key, environmentProof);
                while (cache.size() > 64) cache.remove(cache.keySet().iterator().next());
            }
            return ValidationResult.status(ValidationStatus.NOT_RUN);
        }
    }
}
