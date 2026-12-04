package io.github.arazei.rewrite.recipes.migration.boot4;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.VersionRequirement;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.Plugin;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.Profile;
import org.openrewrite.maven.tree.ResolvedPom;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

record OpenApiGeneratorConfiguration(@Nullable String version, List<Generation> generations) {
    static final String GROUP = "org.openapitools";
    static final String ARTIFACT = "openapi-generator-maven-plugin";

    record Generation(@Nullable String executionId, List<JsonNode> layers, ResolvedPom pom) {
        boolean usesSpring() {
            var name = option("generatorName", false, false);
            return name != null && "spring".equals(pom.getValue(name.asText().strip()));
        }

        boolean hasConfigOption(String name) {
            return option(name, true, false) != null;
        }

        @Nullable String value(String name, @Nullable String fallback) {
            var value = option(name, true, true);
            return value == null ? fallback : pom.getValue(value.asText().strip());
        }

        private @Nullable JsonNode option(String name, boolean configOption, boolean fallbackToConfiguration) {
            for (var layer : layers) {
                var container = configOption ? layer.path("configOptions") : layer;
                var value = container.get(name);
                if (value == null && fallbackToConfiguration) {
                    value = layer.get(name);
                }
                if (value != null || "override".equals(container.path("combine.self").asText())
                        || "override".equals(layer.path("combine.self").asText())) {
                    return value;
                }
            }
            return null;
        }
    }

    static boolean hasPlugin(ResolvedPom pom, Pom requested) {
        return hasPlugin(pom, pom.getPlugins()) || hasPlugin(pom, requested.getPlugins())
                || requested.getProfiles().stream().anyMatch(profile -> hasPlugin(pom, profile.getPlugins()));
    }

    static OpenApiGeneratorConfiguration read(ResolvedPom pom, MavenPomDownloader downloader) throws MavenDownloadingException {
        var plugins = pluginDeclarations(pom, downloader);
        if (plugins.isEmpty()) {
            return new OpenApiGeneratorConfiguration(null, List.of());
        }
        String version = plugins.stream().map(declaration -> declaration.plugin().getVersion()).filter(Objects::nonNull)
                .findFirst().map(pom::getValue).map(String::strip).orElse(null);
        var common = plugins.stream().map(declaration -> declaration.plugin().getConfiguration())
                .filter(Objects::nonNull).toList();
        var executions = new LinkedHashMap<String, List<Plugin.Execution>>();
        for (var declaration : plugins) {
            for (var execution : declaration.plugin().getExecutions()) {
                if (!declaration.inherited() || !"false".equals(execution.getInherited())) {
                    executions.computeIfAbsent(executionId(pom, execution.getId()), id -> new ArrayList<>()).add(execution);
                }
            }
        }
        if (executions.isEmpty()) {
            return new OpenApiGeneratorConfiguration(version, List.of(new Generation(null, common, pom)));
        }
        var generations = new ArrayList<Generation>();
        executions.forEach((id, declarations) -> {
            boolean generates = declarations.stream().anyMatch(execution -> execution.getGoals() != null
                    && execution.getGoals().contains("generate"));
            String phase = declarations.stream().map(Plugin.Execution::getPhase).filter(Objects::nonNull).findFirst().orElse(null);
            if (generates && !"none".equals(pom.getValue(phase))) {
                var configuration = new ArrayList<JsonNode>();
                declarations.stream().map(Plugin.Execution::getConfiguration).filter(Objects::nonNull).forEach(configuration::add);
                configuration.addAll(common);
                generations.add(new Generation(id, configuration, pom));
            }
        });
        return new OpenApiGeneratorConfiguration(version, generations);
    }

    static List<Profile> activeProfiles(ResolvedPom pom, Pom source) {
        return source.getProfiles().stream().filter(profile -> profile.isActive(pom.getActiveProfiles())).toList().reversed();
    }

    static String executionId(ResolvedPom pom, @Nullable String id) {
        return Objects.requireNonNullElse(pom.getValue(id), "default");
    }

    private record Declaration(Plugin plugin, boolean inherited) {
    }

    private static List<Declaration> pluginDeclarations(ResolvedPom pom, MavenPomDownloader downloader)
            throws MavenDownloadingException {
        // Keep the configuration layers. ResolvedPom merges nested plugin configuration only shallowly.
        var plugins = new ArrayList<Declaration>();
        var managed = new ArrayList<Declaration>();
        var visited = new HashSet<Pom>();
        Pom source = pom.getRequested();
        while (visited.add(source)) {
            boolean inherited = source != pom.getRequested();
            for (var profile : activeProfiles(pom, source)) {
                collect(pom, profile.getPlugins(), inherited, plugins);
                collect(pom, profile.getPluginManagement(), inherited, managed);
            }
            collect(pom, source.getPlugins(), inherited, plugins);
            collect(pom, source.getPluginManagement(), inherited, managed);
            var parent = source.getParent();
            if (parent == null) {
                break;
            }
            var gav = new GroupArtifactVersion(pom.getValue(parent.getGroupId()), pom.getValue(parent.getArtifactId()),
                    pom.getValue(parent.getVersion()));
            var version = VersionRequirement.fromVersion(gav.getVersion(), 0)
                    .resolve(gav.asGroupArtifact(), downloader, pom.getRepositories());
            source = downloader.download(gav.withVersion(version), parent.getRelativePath(),
                    pom.withRequested(source), pom.getRepositories());
        }
        if (!plugins.isEmpty()) {
            plugins.addAll(managed);
        }
        return plugins;
    }

    private static void collect(ResolvedPom pom, List<Plugin> candidates, boolean inherited, List<Declaration> declarations) {
        for (var plugin : candidates) {
            if (matches(pom, plugin) && (!inherited || !"false".equals(plugin.getInherited()))) {
                declarations.add(new Declaration(plugin, inherited));
            }
        }
    }

    private static boolean hasPlugin(ResolvedPom pom, List<Plugin> candidates) {
        return candidates.stream().anyMatch(plugin -> matches(pom, plugin));
    }

    private static boolean matches(ResolvedPom pom, Plugin plugin) {
        return GROUP.equals(pom.getValue(plugin.getGroupId())) && ARTIFACT.equals(pom.getValue(plugin.getArtifactId()));
    }
}
