package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.Column;
import org.openrewrite.DataTable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class UnresolvedApiDependencies extends DataTable<UnresolvedApiDependencies.Row> {
    private final String pendingRowsKey;

    UnresolvedApiDependencies(Recipe recipe) {
        super(recipe, "Unresolved API dependency migrations",
                "Maven API dependencies that could not be migrated with the available dependency management and classpaths.");
        pendingRowsKey = getName() + "." + recipe.getName();
    }

    void record(ExecutionContext ctx, Path pom, List<Row> rows) {
        Map<Path, List<Row>> pending = ctx.getMessage(pendingRowsKey);
        if (rows.isEmpty()) {
            if (pending != null) {
                pending.remove(pom);
            }
        } else {
            ctx.<Map<Path, List<Row>>>computeMessageIfAbsent(pendingRowsKey, key -> new ConcurrentHashMap<>())
                    .put(pom, rows);
        }
    }

    void publish(ExecutionContext ctx) {
        Map<Path, List<Row>> pending = ctx.pollMessage(pendingRowsKey);
        if (pending != null) {
            pending.values().forEach(rows -> rows.forEach(row -> insertRow(ctx, row)));
        }
    }

    @Override
    protected boolean allowWritingInThisCycle(ExecutionContext ctx) {
        return true;
    }

    public record Row(
            @Column(displayName = "POM", description = "Path to the Maven POM.") String pom,
            @Column(displayName = "Dependency", description = "Maven coordinates of the desired API artifact.") String dependency,
            @Column(displayName = "Reason", description = "Reason the dependency could not be migrated.") String reason) {
    }
}
