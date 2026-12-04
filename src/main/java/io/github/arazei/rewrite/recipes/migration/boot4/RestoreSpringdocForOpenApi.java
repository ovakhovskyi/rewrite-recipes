package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

public final class RestoreSpringdocForOpenApi extends ScanningRecipe<Map<Path, String>> {
    private static final String GROUP = "org.springdoc";
    private static final String MVC_UI = "springdoc-openapi-starter-webmvc-ui";
    private static final String MVC_API = "springdoc-openapi-starter-webmvc-api";
    private static final String VERSION = "3.2.1";

    @Override
    public String getDisplayName() {
        return "Restore Springdoc for generated Spring MVC OpenAPI code";
    }

    @Override
    public String getDescription() {
        return "Ensure generated Spring Boot 4.1 MVC code using Springdoc has a compatible Springdoc starter on the compile classpath.";
    }

    @Override
    public Map<Path, String> getInitialValue(ExecutionContext ctx) {
        return new ConcurrentHashMap<>();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Map<Path, String> originalStarters) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                String starter = starterOnClasspath(getResolutionResult());
                if (starter != null) {
                    originalStarters.put(document.getSourcePath(), starter);
                }
                return document;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Map<Path, String> originalStarters) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var model = getResolutionResult();
                var pom = model.getPom();
                if (!OpenApiGeneratorConfiguration.hasPlugin(pom, pom.getRequested())) {
                    return document;
                }
                String generatedStarter;
                try {
                    var reactor = model.getProjectPoms();
                    var current = MavenPomModels.resolve(document, model, reactor, ctx);
                    var generator = OpenApiGeneratorConfiguration.read(current, MavenPomModels.downloader(model, reactor, ctx));
                    generatedStarter = generatedStarter(generator);
                } catch (MavenDownloadingException e) {
                    return e.warn(document);
                }
                if (generatedStarter == null) {
                    return document;
                }

                Xml.Tag declaration = directStarter(document.getRoot(), pom);
                String artifact = declaration == null
                        ? selectStarter(document.getSourcePath(), generatedStarter, model, originalStarters)
                        : value(declaration, "artifactId", null, pom);
                if (model.findDependencies(GROUP, artifact, Scope.Compile).stream()
                        .anyMatch(dependency -> "jar".equals(dependency.getType()) && unclassified(dependency.getClassifier())
                                && compatible(dependency.getVersion()))) {
                    return document;
                }

                String managedVersion = pom.getManagedVersion(GROUP, artifact, "jar", null);
                Scope managedScope = pom.getManagedScope(GROUP, artifact, "jar", null);
                if (declaration == null) {
                    String version = compatible(managedVersion) ? "" : "<version>" + VERSION + "</version>\n";
                    String scope = managedScope == null || managedScope == Scope.Compile ? "" : "<scope>compile</scope>\n";
                    String dependency = "<dependency>\n<groupId>" + GROUP + "</groupId>\n<artifactId>" + artifact
                            + "</artifactId>\n" + version + scope + "</dependency>";
                    doAfterVisit(MavenPomModels.addDependency(document.getRoot(), dependency));
                    maybeUpdateModel();
                    return document;
                }

                String version = value(declaration, "version", managedVersion, pom);
                boolean changeVersion = !compatible(version);
                String defaultScope = managedScope == null ? "compile" : managedScope.name();
                boolean changeScope = Scope.fromName(value(declaration, "scope", defaultScope, pom)) != Scope.Compile;
                if (changeVersion) {
                    if (compatible(managedVersion)) {
                        declaration.getChild("version").ifPresent(tag -> doAfterVisit(new RemoveContentVisitor<>(tag, false, false)));
                    } else {
                        setValue(declaration, "version", VERSION);
                    }
                }
                if (changeScope) {
                    setValue(declaration, "scope", "compile");
                }
                if (changeVersion || changeScope) {
                    maybeUpdateModel();
                }
                return document;
            }

            private void setValue(Xml.Tag dependency, String name, String value) {
                Xml.Tag child = dependency.getChild(name).orElse(null);
                if (child == null) {
                    doAfterVisit(new AddToTagVisitor<>(dependency, Xml.Tag.build("<" + name + ">" + value + "</" + name + ">")));
                } else {
                    doAfterVisit(new ChangeTagValueVisitor<>(child, value));
                }
            }
        };
    }

    private static String generatedStarter(OpenApiGeneratorConfiguration generator) {
        var starters = generator.generations().stream().map(RestoreSpringdocForOpenApi::generatedStarter)
                .filter(Objects::nonNull).toList();
        return starters.contains(MVC_UI) ? MVC_UI : starters.stream().findFirst().orElse(null);
    }

    private static String generatedStarter(OpenApiGeneratorConfiguration.Generation generation) {
        if (!"spring".equals(generation.value("generatorName", null))
                || !"spring-boot".equals(generation.value("library", "spring-boot"))
                || !"true".equalsIgnoreCase(generation.value("useSpringBoot4", "false"))
                || !"springdoc".equals(generation.value("documentationProvider", "springdoc"))
                || "true".equalsIgnoreCase(generation.value("reactive", "false"))
                || "true".equalsIgnoreCase(generation.value("skip", "false"))) {
            return null;
        }
        return "false".equalsIgnoreCase(generation.value("useSwaggerUI", "true")) ? MVC_API : MVC_UI;
    }

    private static Xml.Tag directStarter(Xml.Tag root, ResolvedPom pom) {
        List<Xml.Tag> dependencies = root.getChild("dependencies").map(tag -> tag.getChildren("dependency")).orElse(List.of());
        for (String artifact : List.of(MVC_UI, MVC_API)) {
            var declaration = dependencies.stream()
                    .filter(tag -> GROUP.equals(value(tag, "groupId", null, pom))
                            && artifact.equals(value(tag, "artifactId", null, pom))
                            && "jar".equals(value(tag, "type", "jar", pom))
                            && unclassified(value(tag, "classifier", null, pom)))
                    .findFirst().orElse(null);
            if (declaration != null) {
                return declaration;
            }
        }
        return null;
    }

    private static String selectStarter(Path path, String generatedStarter, MavenResolutionResult model,
                                        Map<Path, String> originalStarters) {
        if (MVC_API.equals(generatedStarter)) {
            return MVC_API;
        }
        String original = originalStarters.get(path);
        return original == null ? Objects.requireNonNullElse(starterOnClasspath(model), MVC_UI) : original;
    }

    private static String starterOnClasspath(MavenResolutionResult model) {
        for (String artifact : List.of(MVC_UI, MVC_API)) {
            if (model.findDependencies(GROUP, artifact, Scope.Compile).stream()
                    .anyMatch(dependency -> "jar".equals(dependency.getType()) && unclassified(dependency.getClassifier()))) {
                return artifact;
            }
        }
        return null;
    }

    private static boolean unclassified(String classifier) {
        return classifier == null || classifier.isEmpty();
    }

    private static boolean compatible(String version) {
        // Springdoc 3.1.x and 3.2.x support Spring Boot 4.1.
        return version != null && !version.contains("${") && (version.startsWith("3.1.") || version.startsWith("3.2."));
    }

    private static String value(Xml.Tag tag, String name, String fallback, ResolvedPom pom) {
        return pom.getValue(tag.getChildValue(name).map(String::strip).orElse(fallback));
    }
}
