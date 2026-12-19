package com.casc.unittestagent.util;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;

/** Verification and writing accept the same Java syntax as source analysis, without shared parser state. */
public final class JavaSourceParsing {
    private JavaSourceParsing() { }

    public static CompilationUnit parse(String source) {
        var result = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17)).parse(source);
        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            throw new ParseProblemException(result.getProblems());
        }
        return result.getResult().orElseThrow();
    }
}
