package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenTagInsertionComparator;
import org.openrewrite.maven.internal.InsertDependencyComparator;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.Profile;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.tree.Xml;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

final class MavenPomModels {
    private MavenPomModels() {
    }

    static Pom read(Xml.Document document, MavenResolutionResult model) {
        var raw = RawPom.parse(new ByteArrayInputStream(document.printAllAsBytes()), null)
                .toPom(document.getSourcePath(), model.getPom().getRequested().getRepository());
        var properties = new LinkedHashMap<>(raw.getProperties());
        properties.putAll(model.getUserProperties());
        return raw.withProperties(properties);
    }

    static Map<Path, Pom> reactor(MavenResolutionResult model, Map<Path, Pom> projectPoms) {
        Map<Path, Pom> reactor = new HashMap<>(model.getProjectPoms());
        reactor.putAll(projectPoms);
        return reactor;
    }

    static ResolvedPom resolve(Xml.Document document, MavenResolutionResult model, Map<Path, Pom> reactor,
                               ExecutionContext ctx) throws MavenDownloadingException {
        Pom current = read(document, model);
        reactor.put(document.getSourcePath(), current);
        ResolvedPom previous = model.getPom();
        if (!current.equals(previous.getRequested())) {
            previous = previous.withRequested(current);
        }
        return previous.resolve(ctx, downloader(model, reactor, ctx));
    }

    static Xml.Document refresh(Xml.Document document, Map<Path, Pom> reactor, ExecutionContext ctx)
            throws MavenDownloadingException, MavenDownloadingExceptions {
        var model = document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        var refreshed = model.withPom(resolve(document, model, reactor, ctx))
                .resolveDependencies(downloader(model, reactor, ctx), ctx);
        return document.withMarkers(document.getMarkers().setByType(refreshed));
    }

    static MavenPomDownloader downloader(MavenResolutionResult model, Map<Path, Pom> reactor, ExecutionContext ctx) {
        return new MavenPomDownloader(reactor, ctx, model.getMavenSettings(), model.getActiveProfiles());
    }

    static List<Xml.Tag> directDependencies(Xml.Document document, MavenResolutionResult model) {
        var profiles = model.getPom().getRequested().getProfiles();
        var active = profiles.stream().filter(profile -> profile.isActive(model.getActiveProfiles()))
                .map(Profile::getId).collect(Collectors.toSet());
        if (active.isEmpty()) {
            profiles.stream().filter(profile -> profile.getActivation() != null
                            && Boolean.TRUE.equals(profile.getActivation().getActiveByDefault()))
                    .map(Profile::getId).forEach(active::add);
        }

        var dependencies = new ArrayList<Xml.Tag>();
        document.getRoot().getChild("profiles").stream().flatMap(tag -> tag.getChildren("profile").stream())
                .filter(profile -> active.contains(profile.getChildValue("id").orElse("")))
                .flatMap(profile -> profile.getChild("dependencies").stream())
                .forEach(section -> dependencies.addAll(section.getChildren("dependency")));
        document.getRoot().getChild("dependencies")
                .ifPresent(section -> dependencies.addAll(section.getChildren("dependency")));
        return dependencies;
    }

    static AddToTagVisitor<ExecutionContext> addDependency(Xml.Tag root, String declaration) {
        Xml.Tag dependencies = root.getChild("dependencies").orElse(null);
        if (dependencies == null) {
            Xml.Tag section = Xml.Tag.build("<dependencies>\n" + declaration + "\n</dependencies>");
            return new AddToTagVisitor<>(root, section, new MavenTagInsertionComparator(root.getContent()));
        }
        Xml.Tag dependency = Xml.Tag.build(declaration);
        var comparator = new InsertDependencyComparator(dependencies.getContent() == null ? List.of() : dependencies.getContent(), dependency);
        return new AddToTagVisitor<>(dependencies, dependency, comparator);
    }
}
