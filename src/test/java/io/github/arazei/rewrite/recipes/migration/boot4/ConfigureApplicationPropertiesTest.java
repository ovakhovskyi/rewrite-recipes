package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.yaml.YamlParser;
import org.openrewrite.yaml.tree.Yaml;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

class ConfigureApplicationPropertiesTest {
    private static final String APPLICATION = "service/src/main/resources/application.yml";

    @Test
    void addsNestedPropertiesWithoutChangingProfilesOrExistingSettings() {
        String base = """
                spring:
                  profiles:
                    active: local
                management:
                  endpoints:
                    enabled-by-default: true
                """;
        String profiles = """
                ---
                spring.config.activate.on-profile: prod
                management.otlp.metrics.export.enabled: true
                management.tracing.export.zipkin.endpoint: profile-zipkin
                """;
        assertMigration(base + profiles, base + """
                  opentelemetry:
                    tracing:
                      export:
                        otlp:
                          transport: GRPC
                  otlp:
                    metrics:
                      export:
                        enabled: false
                """ + profiles);
    }

    @Test
    void forcesValuesInMixedNestedAndDottedConfiguration() {
        assertMigration("""
                management.opentelemetry.tracing.export.otlp.transport: 'HTTP' # protocol
                management:
                    otlp.metrics:
                        export: {enabled: "true", step: 30s}
                """, """
                management.opentelemetry.tracing.export.otlp.transport: GRPC # protocol
                management:
                    otlp.metrics:
                        export: {enabled: false, step: 30s}
                """);
    }

    @Test
    void mergesIntoExistingFlowMappingAndDottedGroup() {
        assertMigration("""
                management.opentelemetry.tracing.export.otlp: {endpoint: collector}
                management: {otlp: {metrics: {export: {step: 30s}}}}
                """, """
                management.opentelemetry.tracing.export.otlp: {endpoint: collector, transport: GRPC}
                management: {otlp: {metrics: {export: {step: 30s, enabled: false}}}}
                """);
    }

    @Test
    void replacesZipkinSettingsInBothApplicationFileExtensions() {
        String before = """
                management:
                  zipkin:
                    tracing:
                      endpoint: http://zipkin:9411/api/v2/spans
                      connect-timeout: 2s
                  tracing:
                    sampling:
                      probability: 0.1
                    export.zipkin.endpoint:
                  opentelemetry:
                    tracing:
                      export:
                        otlp:
                          endpoint: http://collector:4317
                management.tracing.export.zipkin.enabled: true
                management.tracing.baggage.enabled: true
                """;
        String after = """
                management:
                  tracing:
                    sampling:
                      probability: 0.1
                  opentelemetry:
                    tracing:
                      export:
                        otlp:
                          endpoint: http://collector:4317
                          transport: GRPC
                  otlp:
                    metrics:
                      export:
                        enabled: false
                management.tracing.baggage.enabled: true
                """;
        for (String name : new String[]{"application.yml", "application.yaml"}) {
            assertMigration("service/src/main/resources/" + name, before, after);
        }
    }

    @Test
    void removesZipkinFromFlowMappingsAndKeepsSiblingEntries() {
        assertMigration("""
                management: {tracing: {export: {zipkin: {endpoint: zipkin}, enabled: true}}}
                """, """
                management: {tracing: {export: {enabled: true}}, opentelemetry: {tracing: {export: {otlp: {transport: GRPC}}}}, otlp: {metrics: {export: {enabled: false}}}}
                """);
    }

    @Test
    void updatesOnlyApplicationPropertiesInsideFeatureValues() {
        String before = """
                image: example/service:1
                management.tracing.export.zipkin.endpoint: unrelated-helm-value
                config:
                  enabled: true
                  blockConfig:
                    %s: |2- # Spring config
                      spring:
                        application:
                          name: service
                      management:
                        tracing:
                          sampling:
                            probability: 0.1
                        zipkin:
                          tracing:
                            endpoint: http://zipkin:9411/api/v2/spans
                      management.tracing.export.zipkin.enabled: true
                      management.opentelemetry.tracing.export.otlp: {endpoint: http://collector:4317}
                      ---
                      spring.config.activate.on-profile: prod
                      management.tracing.export.zipkin.endpoint: profile-zipkin
                    config-init.hcl: |-
                      management.tracing.export.zipkin.endpoint: unrelated-block
                resources:
                  limits:
                    cpu: 100m
                """;
        String after = before.replace("""
                        zipkin:
                          tracing:
                            endpoint: http://zipkin:9411/api/v2/spans
                      management.tracing.export.zipkin.enabled: true
                """, """
                        otlp:
                          metrics:
                            export:
                              enabled: false
                """).replace("{endpoint: http://collector:4317}", "{endpoint: http://collector:4317, transport: GRPC}");
        for (String extension : new String[]{".yaml", ".yml"}) {
            String path = "service/environments/feature/service-values" + extension;
            String input = before.formatted("application" + extension);
            String output = after.formatted("application" + extension);
            assertMigration(path, input, output);
            assertMigration(path, input.replace("\n", "\r\n"), output.replace("\n", "\r\n"));
        }
    }

    @Test
    void leavesOtherFilesAndFeatureValuesWithoutAnApplicationBlockUntouched() {
        for (String path : new String[]{"application.yml", "src/main/resources/application-prod.yml",
                "src/test/resources/application.yml", "environments/feature/service-values.yaml",
                "environments/staging/service-values.yaml"}) {
            var input = parse("management.tracing.export.zipkin.endpoint: zipkin\n", path);
            assertSame(input, migrate(input));
        }
        String values = """
                config:
                  blockConfig:
                    application.yml: |-
                      management.zipkin.tracing.endpoint: zipkin
                """;
        for (String path : new String[]{"environments/staging/service-values.yaml",
                "environments/feature/subdirectory/service-values.yml"}) {
            var input = parse(values, path);
            assertSame(input, migrate(input));
        }
        var profile = parse("spring.config.activate.on-profile: prod\n", APPLICATION);
        assertSame(profile, migrate(profile));
    }

    private static void assertMigration(String before, String after) {
        assertMigration(APPLICATION, before, after);
    }

    private static void assertMigration(String path, String before, String after) {
        String actual = migrate(parse(before, path)).printAll();
        assertEquals(after, actual);
        var reparsed = parse(actual, path);
        assertSame(reparsed, migrate(reparsed));
    }

    private static Yaml.Documents parse(String source, String path) {
        return assertInstanceOf(Yaml.Documents.class, YamlParser.builder().build().parse(source).findFirst().orElseThrow())
                .withSourcePath(Path.of(path));
    }

    private static Yaml.Documents migrate(Yaml.Documents input) {
        return (Yaml.Documents) new ConfigureApplicationProperties().getVisitor()
                .visit(input, new InMemoryExecutionContext());
    }
}
