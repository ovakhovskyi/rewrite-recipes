package io.github.arazei.rewrite.recipes.migration.boot4;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.AddOrUpdateChild;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.MapTagChildrenVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import static io.github.arazei.rewrite.recipes.migration.boot4.OpenApiGeneratorConfiguration.ARTIFACT;
import static io.github.arazei.rewrite.recipes.migration.boot4.OpenApiGeneratorConfiguration.GROUP;
import static io.github.arazei.rewrite.recipes.migration.boot4.OpenApiGeneratorConfiguration.executionId;

public final class EnableSpringOpenApiJspecify extends ScanningRecipe<Map<Path, Pom>> {
    private static final String USE_JSPECIFY = "useJspecify";
    private static final String FLAG_XML = "<useJspecify>true</useJspecify>";
    private static final VersionComparator SUPPORTED = Objects.requireNonNull(Semver.validate("[7.28.0,)", null).getValue());

    @Override
    public String getDisplayName() {
        return "Enable JSpecify for the Spring OpenAPI generator";
    }

    @Override
    public String getDescription() {
        return "Enable JSpecify for Spring generation with OpenAPI Generator 7.28.0 or later when the setting is absent.";
    }

    @Override
    public boolean causesAnotherCycle() {
        // Child modules can inherit plugin configuration from POMs edited in this cycle.
        return true;
    }

    @Override
    public Map<Path, Pom> getInitialValue(ExecutionContext ctx) {
        return new ConcurrentHashMap<>();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Map<Path, Pom> projectPoms) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                projectPoms.put(document.getSourcePath(), MavenPomModels.read(document, getResolutionResult()));
                return document;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Map<Path, Pom> projectPoms) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var model = getResolutionResult();
                var requested = MavenPomModels.read(document, model);
                projectPoms.put(document.getSourcePath(), requested);
                if (!OpenApiGeneratorConfiguration.hasPlugin(model.getPom(), requested)) {
                    return document;
                }

                var reactor = MavenPomModels.reactor(model, projectPoms);
                try {
                    var pom = MavenPomModels.resolve(document, model, reactor, ctx);
                    var downloader = MavenPomModels.downloader(model, reactor, ctx);
                    var generator = OpenApiGeneratorConfiguration.read(pom, downloader);
                    if (!supportsJspecify(generator)) {
                        return document;
                    }
                    var spring = generator.generations().stream().filter(OpenApiGeneratorConfiguration.Generation::usesSpring)
                            .filter(generation -> !generation.hasConfigOption(USE_JSPECIFY)).toList();
                    if (spring.isEmpty()) {
                        return document;
                    }
                    var ineligibleChildren = new ArrayList<OpenApiGeneratorConfiguration.Generation>();
                    findIneligibleChildGenerations(model, downloader, ineligibleChildren);
                    var scopes = spring.stream().filter(generation -> ineligibleChildren.stream()
                            .noneMatch(other -> generation.executionId() == null || generation.executionId().equals(other.executionId())))
                            .map(OpenApiGeneratorConfiguration.Generation::executionId).toList();
                    if (scopes.isEmpty()) {
                        return document;
                    }
                    var root = updateBuild(document.getRoot(), getCursor(), pom, scopes);
                    if (root == document.getRoot()) {
                        return document;
                    }
                    var updated = MavenPomModels.refresh(document.withRoot(root), reactor, ctx);
                    projectPoms.put(document.getSourcePath(), MavenPomModels.read(updated, model));
                    return updated;
                } catch (MavenDownloadingException e) {
                    return e.warn(document);
                } catch (MavenDownloadingExceptions e) {
                    return e.warn(document);
                }
            }
        };
    }

    private static boolean supportsJspecify(OpenApiGeneratorConfiguration generator) {
        return generator.version() != null && SUPPORTED.isValid(null, generator.version());
    }

    private static void findIneligibleChildGenerations(MavenResolutionResult model, MavenPomDownloader downloader,
                                                       List<OpenApiGeneratorConfiguration.Generation> result) throws MavenDownloadingException {
        for (var module : model.getModules()) {
            var pom = module.getPom();
            if (OpenApiGeneratorConfiguration.hasPlugin(pom, pom.getRequested())) {
                var generator = OpenApiGeneratorConfiguration.read(pom, downloader);
                for (var generation : generator.generations()) {
                    if ((!generation.usesSpring() || !supportsJspecify(generator)) && !generation.hasConfigOption(USE_JSPECIFY)) {
                        result.add(generation);
                    }
                }
            }
            findIneligibleChildGenerations(module, downloader, result);
        }
    }

    private static Xml.Tag updateBuild(Xml.Tag root, Cursor document, ResolvedPom pom, List<@Nullable String> scopes) {
        var rootCursor = new Cursor(document, root);
        var profile = OpenApiGeneratorConfiguration.activeProfiles(pom, pom.getRequested()).stream()
                .flatMap(active -> root.getChild("profiles").stream().flatMap(profiles -> profiles.getChildren("profile").stream())
                        .filter(tag -> tag.getChildValue("id").filter(id -> id.equals(active.getId())).isPresent()))
                .filter(tag -> findPlugin(tag, pom) != null).findFirst().orElse(null);
        if (profile == null) {
            return updatePlugin(root, document, pom, scopes);
        }
        var profiles = root.getChild("profiles").orElseThrow();
        var updated = updatePlugin(profile, new Cursor(rootCursor, profiles), pom, scopes);
        return replaceChild(root, profiles, replaceChild(profiles, profile, updated));
    }

    private static Xml.@Nullable Tag findPlugin(Xml.Tag scope, ResolvedPom pom) {
        return scope.getChild("build").flatMap(build -> build.getChild("plugins")).stream()
                .flatMap(plugins -> plugins.getChildren("plugin").stream())
                .filter(plugin -> GROUP.equals(pom.getValue(plugin.getChildValue("groupId").orElse(null)))
                        && ARTIFACT.equals(pom.getValue(plugin.getChildValue("artifactId").orElse(null))))
                .findFirst().orElse(null);
    }

    private static Xml.Tag updatePlugin(Xml.Tag scope, Cursor parent, ResolvedPom pom, List<@Nullable String> scopes) {
        var scopeCursor = new Cursor(parent, scope);
        var oldBuild = scope.getChild("build").orElse(null);
        var build = oldBuild == null ? Xml.Tag.build("<build/>") : oldBuild;
        var oldPlugins = build.getChild("plugins").orElse(null);
        var plugins = oldPlugins == null ? Xml.Tag.build("<plugins/>") : oldPlugins;
        var pluginsCursor = new Cursor(new Cursor(scopeCursor, build), plugins);
        var oldPlugin = findPlugin(scope, pom);
        var plugin = oldPlugin == null ? Xml.Tag.build("""
                <plugin>
                    <groupId>org.openapitools</groupId>
                    <artifactId>openapi-generator-maven-plugin</artifactId>
                </plugin>""") : oldPlugin;
        var updated = scopes.getFirst() == null ? addFlag(plugin, pluginsCursor) : addFlags(plugin, pluginsCursor, pom, scopes);
        var updatedPlugins = writeChild(plugins, oldPlugin, updated, pluginsCursor.getParentOrThrow());
        var updatedBuild = writeChild(build, oldPlugins, updatedPlugins, scopeCursor);
        return writeChild(scope, oldBuild, updatedBuild, parent);
    }

    private static Xml.Tag addFlags(Xml.Tag plugin, Cursor parent, ResolvedPom pom, List<@Nullable String> springExecutions) {
        var pluginCursor = new Cursor(parent, plugin);
        var oldExecutions = plugin.getChild("executions").orElse(null);
        var executions = oldExecutions == null ? Xml.Tag.build("<executions/>") : oldExecutions;
        for (String id : springExecutions) {
            var oldExecution = executions.getChildren("execution").stream()
                    .filter(tag -> executionId(pom, tag.getChildValue("id").orElse(null)).equals(id)).findFirst().orElse(null);
            var execution = oldExecution;
            if (oldExecution == null) {
                String escapedId = Objects.requireNonNull(id).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                execution = Xml.Tag.build("<execution>\n    <id>" + escapedId + "</id>\n</execution>");
            }
            var updated = addFlag(execution, new Cursor(pluginCursor, executions));
            executions = writeChild(executions, oldExecution, updated, pluginCursor);
        }
        return writeChild(plugin, oldExecutions, executions, parent);
    }

    private static Xml.Tag writeChild(Xml.Tag parent, Xml.@Nullable Tag oldChild, Xml.Tag updated, Cursor parentCursor) {
        return oldChild == null ? AddToTagVisitor.addToTag(parent, updated, parentCursor)
                : replaceChild(parent, oldChild, updated);
    }

    private static Xml.Tag replaceChild(Xml.Tag parent, Xml.Tag oldChild, Xml.Tag updated) {
        return oldChild == updated ? parent : MapTagChildrenVisitor.mapChildren(parent, child -> child == oldChild ? updated : child);
    }

    private static Xml.Tag addFlag(Xml.Tag scope, Cursor parent) {
        var configuration = scope.getChild("configuration").orElse(null);
        if (configuration == null) {
            return AddToTagVisitor.addToTag(scope, Xml.Tag.build("<configuration>\n    <configOptions>\n        "
                    + FLAG_XML + "\n    </configOptions>\n</configuration>"), parent);
        }
        var options = configuration.getChild("configOptions").orElse(null);
        if (options == null) {
            return AddOrUpdateChild.addOrUpdateChild(scope, configuration,
                    Xml.Tag.build("<configOptions>\n    " + FLAG_XML + "\n</configOptions>"), parent);
        }
        return options.getChild(USE_JSPECIFY).isPresent() ? scope
                : AddOrUpdateChild.addOrUpdateChild(scope, options, Xml.Tag.build(FLAG_XML), parent);
    }
}
