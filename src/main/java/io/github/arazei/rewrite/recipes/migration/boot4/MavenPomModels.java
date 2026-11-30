package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenTagInsertionComparator;
import org.openrewrite.maven.internal.InsertDependencyComparator;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.tree.Xml;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    static MavenPomDownloader downloader(MavenResolutionResult model, Map<Path, Pom> reactor, ExecutionContext ctx) {
        return new MavenPomDownloader(reactor, ctx, model.getMavenSettings(), model.getActiveProfiles());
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
