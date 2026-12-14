package com.shahrtech.gitlabreport.service.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class JavaAstParserServiceTest {

    private final JavaAstParserService parser =
            new JavaAstParserService();

    @Test
    void shouldParseSpringBatchExcelWriter() {

        // Given
        String source = """
                package test;

                import org.springframework.beans.factory.annotation.Value;

                public abstract class ExcelWriter<T> {

                    @Value("#{jobParameters['filePath']}")
                    private String path;

                    @Value("#{jobParameters['objectKey']}")
                    private String objectKey;

                    @SuppressWarnings("unchecked")
                    protected <P> P getParam(String key) {
                        return null;
                    }

                    protected void process() {
                        if (true) {
                            System.out.println("test");
                        } else {
                            System.out.println("else");
                        }
                    }
                }
                """;

        // When
        CompilationUnit cu = parser.parse(source);

        // Then
        assertNotNull(cu);

        // Verify class declaration
        var classes =
                cu.findAll(ClassOrInterfaceDeclaration.class);

        assertEquals(1, classes.size());
        assertEquals("ExcelWriter", classes.get(0).getNameAsString());
        assertTrue(classes.get(0).isAbstract());

        // Verify Value annotations
        long valueAnnotations = cu.findAll(AnnotationExpr.class)
                .stream()
                .filter(a -> a.getNameAsString().equals("Value"))
                .count();

        assertEquals(2, valueAnnotations);

        // Verify SuppressWarnings annotation
        assertTrue(
                cu.findAll(AnnotationExpr.class)
                        .stream()
                        .anyMatch(a ->
                                a.getNameAsString().equals("SuppressWarnings")
                        )
        );

        // Verify generic method
        assertTrue(
                cu.findAll(
                                com.github.javaparser.ast.body.MethodDeclaration.class
                        ).stream()
                        .anyMatch(m ->
                                m.getNameAsString().equals("getParam")
                                        && m.getTypeParameters().size() == 1
                        )
        );

        // Verify if/else structure
        var ifStatements = cu.findAll(IfStmt.class);

        assertEquals(1, ifStatements.size());
        assertTrue(ifStatements.get(0).getElseStmt().isPresent());
    }


    @Test
    void shouldParseRealExcelWriterFile() throws Exception {

        Path path = Path.of(
                "C:\\work\\smartis3\\wallet-service\\src\\main\\java\\com\\shahrtech\\payment\\service\\app\\walletservice\\batch\\excel\\ExcelWriter.java"
        );

        String source = Files.readString(path);

        CompilationUnit cu = parser.parse(source);

        assertNotNull(cu);

        assertTrue(
                cu.findAll(ClassOrInterfaceDeclaration.class)
                        .stream()
                        .anyMatch(c -> c.getNameAsString().equals("ExcelWriter"))
        );

        assertEquals(
                2,
                cu.findAll(AnnotationExpr.class)
                        .stream()
                        .filter(a -> a.getNameAsString().equals("Value"))
                        .count()
        );
    }
}
