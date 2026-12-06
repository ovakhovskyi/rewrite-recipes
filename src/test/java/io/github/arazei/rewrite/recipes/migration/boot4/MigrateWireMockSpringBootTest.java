package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.tree.J;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrateWireMockSpringBootTest {
    private static final String OLD_IMPORT = "import org.springframework.cloud.contract.wiremock.AutoConfigureWireMock;";
    private static final String NEW_IMPORT = "import org.wiremock.spring.EnableWireMock;";
    private final MigrateWireMockSpringBoot recipe = new MigrateWireMockSpringBoot();
    private final InMemoryExecutionContext ctx = new InMemoryExecutionContext(error -> { throw new AssertionError(error); });

    @Test
    void preservesPortsAndStubPatternsInAValidWireMockConfiguration() {
        String after = migrate("""
                package example;

                import org.springframework.cloud.contract.wiremock.AutoConfigureWireMock;

                @AutoConfigureWireMock(port = 0, httpsPort = 8443,
                        stubs = {Base.SERVICE_STUBS, "classpath:shared"})
                abstract class Base {
                    static final String SERVICE_STUBS = "classpath*:wiremock/**/*.json";
                }
                """);

        assertTrue(after.contains(NEW_IMPORT), after);
        assertTrue(after.contains("import org.wiremock.spring.ConfigureWireMock;"), after);
        assertFalse(after.contains(OLD_IMPORT), after);
        assertTrue(after.contains("@EnableWireMock(@ConfigureWireMock("), after);
        assertTrue(after.contains("port = 0,") && after.contains("httpsPort = 8443,"), after);
        assertTrue(after.contains("extensions = Base.WireMockStubMappings.class"), after);
        assertTrue(after.contains("new String[]{Base.SERVICE_STUBS, \"classpath:shared\"}"), after);
        assertTrue(rewrite(after).isEmpty());
    }

    @Test
    void repairsAlreadyRenamedAnnotationWithAClasspathPattern() {
        String after = migrate("""
                package example;

                import org.wiremock.spring.EnableWireMock;

                @EnableWireMock(stubs = "classpath*:wiremock/**/*.json")
                abstract class Base {}
                """);

        assertTrue(after.contains("@EnableWireMock(@ConfigureWireMock("), after);
        assertTrue(after.contains("extensions = Base.WireMockStubMappings.class"), after);
        assertTrue(after.contains("new String[]{\"classpath*:wiremock/**/*.json\"}"), after);
        assertFalse(after.contains("stubs = "), after);
        assertTrue(rewrite(after).isEmpty());
    }

    @Test
    void preservesASingleBodyFilesRootAndLegacyDefaultPort() {
        String after = migrate("""
                package example;

                @org.springframework.cloud.contract.wiremock.AutoConfigureWireMock(files = "classpath:/responses")
                class Base {}
                """);

        assertTrue(after.contains("@EnableWireMock(@ConfigureWireMock(") && after.contains("port = 8080,"), after);
        assertTrue(after.contains("filesUnderClasspath = \"responses\""), after);
        assertFalse(after.contains("class WireMockStubMappings"), after);
    }

    @Test
    void leavesValidWireMockAndUnrelatedAnnotationsAlone() {
        assertTrue(rewrite("""
                package example;

                import org.wiremock.spring.ConfigureWireMock;
                import org.wiremock.spring.EnableWireMock;

                @EnableWireMock(@ConfigureWireMock(port = 0))
                class Configured {}

                @interface AutoConfigureWireMock {
                    String stubs();
                }

                @AutoConfigureWireMock(stubs = "unrelated")
                class Other {}
                """).isEmpty());
    }

    @Test
    void rejectsBodyFilesConfigurationsThatCannotBePreserved() {
        var error = assertThrows(IllegalStateException.class, () -> rewrite("""
                import org.springframework.cloud.contract.wiremock.AutoConfigureWireMock;

                @AutoConfigureWireMock(files = {"classpath:one", "classpath:two"})
                class Base {}
                """));
        assertTrue(error.getMessage().contains("src/test/java/example/Base.java"), error.getMessage());
    }

    private String migrate(String source) {
        var results = rewrite(source);
        assertEquals(1, results.size());
        return results.getFirst().getAfter().printAll();
    }

    private List<org.openrewrite.Result> rewrite(String source) {
        SourceFile parsed = JavaParser.fromJavaVersion().dependsOn(
                        """
                        package org.springframework.cloud.contract.wiremock;
                        public @interface AutoConfigureWireMock {
                            int port() default 8080;
                            int httpsPort() default -1;
                            String[] stubs() default {};
                            String[] files() default {};
                        }
                        """,
                        "package org.wiremock.spring; public @interface EnableWireMock { ConfigureWireMock[] value() default {}; }",
                        "package org.wiremock.spring; public @interface ConfigureWireMock { int port() default 0; }"
                ).build().parse(ctx, source).findFirst().orElseThrow();
        var java = assertInstanceOf(J.CompilationUnit.class, parsed).withSourcePath(Path.of("src/test/java/example/Base.java"));
        return recipe.run(new InMemoryLargeSourceSet(List.of(java)), ctx).getChangeset().getAllResults();
    }
}
