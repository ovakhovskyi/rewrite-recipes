package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.text.PlainText;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class MigrateSpringBootLayeredDockerfileTest {
    private static final String LEGACY = """
            FROM eclipse-temurin:25 AS compile
            USER myraif
            ARG JAR_FILE=target/*.jar
            COPY ${JAR_FILE} app.jar
            # Keep this comment
            RUN java -Djarmode=layertools -jar app.jar extract

            FROM eclipse-temurin:25
            VOLUME /tmp
            COPY --from=compile /app/dependencies/ ./
            COPY --from=compile /app/snapshot-dependencies/ ./
            COPY --from=compile /app/spring-boot-loader/ ./
            COPY --from=compile /app/application/ ./
            ENTRYPOINT [ "java", \\
                "--add-opens", "java.base/java.lang.invoke=ALL-UNNAMED",\\
                "org.springframework.boot.loader.launch.JarLauncher"]
            """;
    private static final String PARTIALLY_MIGRATED = LEGACY
            .replace("FROM eclipse-temurin:25 AS compile", "FROM eclipse-temurin:25 as compile\nWORKDIR /app")
            .replace("VOLUME /tmp", "VOLUME /tmp\nWORKDIR /app")
            .replace("-Djarmode=layertools -jar app.jar extract",
                    "-Djarmode=tools -jar app.jar extract --layers --destination extracted")
            .replace("--from=compile /app/", "--from=compile /app/extracted/");
    private static final String TOOLS_LAUNCHER_LAYOUT = LEGACY
            .replace(" AS compile\n", " AS compile\nWORKDIR /app\n")
            .replace("VOLUME /tmp", "WORKDIR /app\nVOLUME /tmp")
            .replace("-Djarmode=layertools -jar app.jar extract",
                    "-Djarmode=tools -jar app.jar extract --layers --launcher --destination . --force");
    private static final String ARGUMENT_LAYOUT = """
            FROM eclipse-temurin:25 AS builder

            ARG JAR_FILE=target/*.jar
            WORKDIR /builder_dir
            COPY ${JAR_FILE} app.jar
            HEALTHCHECK NONE
            RUN java -Djarmode=layertools -jar app.jar extract

            FROM eclipse-temurin:25
            VOLUME /tmp

            ARG BUILDER_DIR=builder_dir
            ARG USER=myraif

            COPY --from=builder /${BUILDER_DIR}/dependencies/ /app/
            COPY --from=builder /${BUILDER_DIR}/snapshot-dependencies/ /app/
            COPY --from=builder /${BUILDER_DIR}/spring-boot-loader/ /app/
            COPY --from=builder /${BUILDER_DIR}/application/ /app/

            WORKDIR /app/
            USER ${USER}
            ENV TZ=Europe/Kyiv
            EXPOSE 8080

            ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
            """;

    @Test
    void migratesAllPartsTogetherAndPreservesFormattingAndOptions() {
        String expected = """
                FROM eclipse-temurin:25 AS compile
                USER myraif
                ARG JAR_FILE=target/*.jar
                COPY ${JAR_FILE} application.jar
                # Keep this comment
                RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

                FROM eclipse-temurin:25
                VOLUME /tmp
                COPY --from=compile /app/extracted/dependencies/ ./
                COPY --from=compile /app/extracted/snapshot-dependencies/ ./
                COPY --from=compile /app/extracted/spring-boot-loader/ ./
                COPY --from=compile /app/extracted/application/ ./
                ENTRYPOINT [ "java", \\
                    "--add-opens", "java.base/java.lang.invoke=ALL-UNNAMED",\\
                    "-jar", "application.jar"]
                """;
        PlainText migrated = migrate(dockerfile(LEGACY.stripTrailing().replace("\n", "\r\n")));
        assertEquals(expected.stripTrailing().replace("\n", "\r\n"), migrated.getText());
        assertSame(migrated, migrate(migrated));
    }

    @Test
    void fixesOnlyTheEntrypointForAnAlreadyExtractedToolsLayout() {
        String before = PARTIALLY_MIGRATED.stripTrailing() + " \r\n";
        PlainText migrated = migrate(dockerfile(before));
        assertEquals(before.replace("\"org.springframework.boot.loader.launch.JarLauncher\"", "\"-jar\", \"app.jar\""),
                migrated.getText());
        assertSame(migrated, migrate(migrated));

        String custom = PARTIALLY_MIGRATED.replace("app.jar", "service.jar").replace("extracted", "boot-layers");
        assertEquals(custom.replace("\"org.springframework.boot.loader.launch.JarLauncher\"", "\"-jar\", \"service.jar\""),
                migrate(dockerfile(custom)).getText());

        String withOtherCopy = before.replace("ENTRYPOINT", "COPY --from=compile /app/assets/vendor/dependencies/ ./\nENTRYPOINT");
        assertEquals(withOtherCopy.replace("\"org.springframework.boot.loader.launch.JarLauncher\"", "\"-jar\", \"app.jar\""),
                migrate(dockerfile(withOtherCopy)).getText());
    }

    @Test
    void migratesToolsLauncherExtractionToAnExecutableJar() {
        String before = TOOLS_LAUNCHER_LAYOUT;
        String expected = before.replace(" --launcher", "")
                .replace("\"org.springframework.boot.loader.launch.JarLauncher\"", "\"-jar\", \"app.jar\"");

        PlainText migrated = migrate(dockerfile(before));
        assertEquals(expected, migrated.getText());
        assertSame(migrated, migrate(migrated));

        String reordered = before.replace("--layers --launcher --destination . --force",
                "--destination . --force --launcher --layers");
        assertEquals(expected.replace("--layers --destination . --force", "--destination . --force --layers"),
                migrate(dockerfile(reordered)).getText());
    }

    @Test
    void keepsToolsLauncherExtractionWhenAnotherStageUsesItsExplodedLayers() {
        String before = TOOLS_LAUNCHER_LAYOUT + "\nFROM scratch\nCOPY --from=compile /app/application/ /assets/\n";
        PlainText input = dockerfile(before);
        assertSame(input, migrate(input));
    }

    @Test
    void migratesSeparateBuilderWorkdirWithAnArgumentAndAbsoluteDestinations() {
        String expected = ARGUMENT_LAYOUT
                .replace("COPY ${JAR_FILE} app.jar", "COPY ${JAR_FILE} application.jar")
                .replace("-Djarmode=layertools -jar app.jar extract",
                        "-Djarmode=tools -jar application.jar extract --layers --destination extracted")
                .replace("--from=builder /${BUILDER_DIR}/", "--from=builder /${BUILDER_DIR}/extracted/")
                .replace("\"org.springframework.boot.loader.launch.JarLauncher\"", "\"-jar\", \"application.jar\"");

        PlainText migrated = migrate(dockerfile(ARGUMENT_LAYOUT));
        assertEquals(expected, migrated.getText());
        assertSame(migrated, migrate(migrated));

        String literal = ARGUMENT_LAYOUT.replace("/${BUILDER_DIR}/", "/builder_dir/");
        assertEquals(expected.replace("/${BUILDER_DIR}/", "/builder_dir/"), migrate(dockerfile(literal)).getText());
    }

    @Test
    void fixesTheEntrypointForAnAlreadyExtractedArgumentBasedLayout() {
        String before = ARGUMENT_LAYOUT
                .replace("app.jar", "service.jar")
                .replace("-Djarmode=layertools -jar service.jar extract",
                        "-Djarmode=tools -jar service.jar extract --layers --destination boot-layers")
                .replace("--from=builder /${BUILDER_DIR}/", "--from=builder /${BUILDER_DIR}/boot-layers/");

        PlainText migrated = migrate(dockerfile(before));
        assertEquals(before.replace("\"org.springframework.boot.loader.launch.JarLauncher\"", "\"-jar\", \"service.jar\""),
                migrated.getText());
        assertSame(migrated, migrate(migrated));
    }

    @Test
    void skipsArgumentLayoutsWithUnresolvedSourcesOrWrongDestinations() {
        for (String text : new String[]{
                ARGUMENT_LAYOUT.replace("ARG BUILDER_DIR=builder_dir\n", ""),
                ARGUMENT_LAYOUT.replace("ARG BUILDER_DIR=builder_dir", "ARG BUILDER_DIR=other_dir"),
                ARGUMENT_LAYOUT.replace("ARG USER=myraif", "ENV BUILDER_DIR=other_dir\nARG USER=myraif"),
                ARGUMENT_LAYOUT.replace("ARG BUILDER_DIR=builder_dir\n", "")
                        .replace("WORKDIR /app/", "ARG BUILDER_DIR=builder_dir\nWORKDIR /app/"),
                ARGUMENT_LAYOUT.replace("/application/ /app/", "/application/ /elsewhere/"),
                ARGUMENT_LAYOUT.replace("/application/ /app/", "/application/ ./"),
                ARGUMENT_LAYOUT + "\nFROM scratch\nARG BUILDER_DIR=builder_dir\n" +
                        "COPY --from=builder /${BUILDER_DIR}/dependencies/ /deps\n"}) {
            PlainText input = dockerfile(text);
            assertSame(input, migrate(input), text);
        }
    }

    @Test
    void skipsToolsLayoutsWithMissingOrMismatchedLayers() {
        for (String text : new String[]{
                PARTIALLY_MIGRATED.replace("COPY --from=compile /app/extracted/application/ ./\n", ""),
                PARTIALLY_MIGRATED.replace("/app/extracted/application/", "/app/elsewhere/application/"),
                PARTIALLY_MIGRATED.replace("--from=compile /app/extracted/application/", "--from=other /app/extracted/application/"),
                PARTIALLY_MIGRATED.replace("--destination extracted", "--destination extracted --application-filename custom.jar")}) {
            PlainText input = dockerfile(text);
            assertSame(input, migrate(input));
        }
    }

    @Test
    void leavesTheBuilderAloneWhenTheRuntimeLayoutDoesNotMatch() {
        PlainText incomplete = dockerfile(LEGACY.replace("COPY --from=compile /app/application/ ./\n", ""));
        assertSame(incomplete, migrate(incomplete));

        PlainText wrongLauncher = dockerfile(LEGACY.replace(".JarLauncher", ".PropertiesLauncher"));
        assertSame(wrongLauncher, migrate(wrongLauncher));

        PlainText otherConsumer = dockerfile(LEGACY + "\nFROM scratch\nCOPY --from=compile /app/dependencies/ /deps\n");
        assertSame(otherConsumer, migrate(otherConsumer));
    }

    private static PlainText dockerfile(String text) {
        return PlainText.builder().sourcePath(Path.of("service/Dockerfile")).text(text).build();
    }

    private static PlainText migrate(PlainText text) {
        return (PlainText) new MigrateSpringBootLayeredDockerfile().getVisitor().visit(text, new InMemoryExecutionContext());
    }
}
