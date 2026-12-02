package io.github.arazei.rewrite.recipes.migration.boot4;

import java.util.List;

public final class AlignSwaggerAnnotations extends MigrateSwaggerDependencies {
    public AlignSwaggerAnnotations() {
        super(List.of(ANNOTATIONS));
    }

    @Override
    public String getDisplayName() {
        return "Align Swagger annotations with Swagger 3";
    }

    @Override
    public String getDescription() {
        return "Align Swagger annotations with Swagger Core 3 or the effective Maven dependency management and remove Jakarta duplicates.";
    }
}
