package com.shahrtech.gitlabreport.service.parser;

import com.github.javaparser.*;
import com.github.javaparser.ast.CompilationUnit;
import org.springframework.stereotype.Service;

@Service
public class JavaAstParserService {

    private final JavaParser parser;

    public JavaAstParserService() {
        ParserConfiguration configuration =
                new ParserConfiguration();

        configuration.setLanguageLevel(
                ParserConfiguration.LanguageLevel.JAVA_21
        );

        this.parser = new JavaParser(configuration);
    }

    public CompilationUnit parse(String sourceCode) {

        ParseResult<CompilationUnit> result =
                parser.parse(sourceCode);

        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            throw new IllegalArgumentException(
                    "Failed to parse Java source: "
                            + result.getProblems()
            );
        }

        return result.getResult().get();
    }

    /**
     * Tolerant parsing used by the static architecture analyzer. Repository sources are
     * third-party files we do not control; when a file cannot be parsed (exotic syntax,
     * truncated download, newer language features), the strict {@link #parse(String)}
     * behavior is preserved for callers that need it, while analysis falls back to the
     * legacy regex extractor so no endpoint evidence is silently lost.
     */
    public ParseResult<CompilationUnit> parseTolerant(String sourceCode) {
        try {
            return parser.parse(sourceCode);
        } catch (Exception e) {
            return new ParseResult<>(new Problem() {
                @Override
                public int getPosition() { return 1; }

                @Override
                public String getMessage() {
                    return e.getClass().getSimpleName() + ": " + e.getMessage();
                }
            });
        }
    }
}