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
}