# rewrite-avro-trust

A Maven project containing an OpenRewrite recipe for migrating Spring Boot services to Apache Avro 1.12.2.

## Build

From the project directory:

```bash
mvn clean install
```

A JDK 25 is required to build and run the recipe. The `mvn -version` command shows which JDK Maven uses. `mvn clean install` installs `io.github.arazei:rewrite-recipes` at the version declared in `pom.xml`.

## Running in a service

From the root of the target Maven project, activate the Java recipe directly:

```bash
mvn org.openrewrite.maven:rewrite-maven-plugin:6.25.0:dryRunNoFork \
  -Drewrite.recipeArtifactCoordinates=io.github.arazei:rewrite-recipes:0.0.8 \
  -Drewrite.activeRecipes=io.github.arazei.rewrite.recipes.ConfigureAvroTrust \
  -Drewrite.exportDatatables=true
```

Review `target/rewrite/rewrite.patch`. To apply the changes, replace `:dryRunNoFork` with `:runNoFork` and rerun the command. If you use a corporate `settings.xml`, pass `-s /path/to/settings.xml` during both installation and execution. Both commands must use the same local Maven repository.

No additional `.avsc` mask is needed: if the plugin passes only the schema path, the recipe reads it from disk. Only files included in the plugin's source set are considered. If `plainTextMasks` is overridden in the plugin configuration, ensure the list includes `**/META-INF/spring.factories`. Run the recipe against the complete main source and resource set, including any existing initializer and `spring.factories`. If the recipe is part of a migration that updates the BOM, run it **after** the update, when Avro 1.12.2 is resolved on the classpath.

### Migrate to Java 25 and Spring Boot 4

The [composite recipe](examples/migration-boot4.yml) upgrades to Java 25 and the latest Spring Boot `4.1.x` release. Arconia's Spring Boot migration includes the Jackson 2 → 3 recipe. The composite also updates OpenAPI Generator's `spring` configuration for Boot 4 and Jackson 3, runs OpenRewrite's Testcontainers 2 migration, and configures Avro trust for the package prefixes listed in the YAML. Install the recipe JAR as described above, then run this from the root of the target service on JDK 25:

```bash
mvn -s settings.xml -U \
  org.openrewrite.maven:rewrite-maven-plugin:6.46.1:dryRun \
  -Drewrite.recipeArtifactCoordinates="org.openrewrite.recipe:rewrite-static-analysis:2.41.1,org.openrewrite.recipe:rewrite-migrate-java:3.42.1,io.arconia.migrations:rewrite-spring:1.10.0,org.openrewrite.recipe:rewrite-spring:6.37.1,org.openrewrite.recipe:rewrite-testing-frameworks:3.44.0,io.github.arazei:rewrite-recipes:0.0.8" \
  -Drewrite.activeRecipes=io.github.arazei.rewrite.recipes.UpgradeToJava25AndSpringBoot4 \
  '-Drewrite.configLocation=/path/to/openrewrite/examples/migration-boot4.yml' \
  '-Drewrite.additionalPlainTextMasks=**/Dockerfile' \
  -Drewrite.failOnInvalidActiveRecipes=true \
  -Drewrite.exportDatatables=true
```

Review `target/rewrite/rewrite.patch` and replace `:dryRun` with `:run` to apply it in an isolated checkout. If the service fails during the preliminary Maven build, invoke `:dryRunNoFork` to preview or `:runNoFork` to apply directly. After applying the migration, run `mvn -s settings.xml clean verify` in a separate Maven invocation to rebuild and test with the updated POM. Use the resulting patch after verification succeeds.

In one invocation, the composite migrates Jackson and the platform BOM, restores Springdoc, and reconciles the Swagger classpath. `UpgradeApacheAvro` updates matching Maven declarations for `org.apache.avro:avro` and `org.apache.avro:avro-maven-plugin` to `1.12.2` after the MyRaif BOM migration. The next cycle inspects the migrated starter sources before centralizing unmanaged dependency versions. The composite checks the resulting compile and runtime classpaths for Avro 1.12.2 before registering package trust.

The composite runs OpenRewrite's Spring Kafka 4 migration. It replaces fully qualified Spring Kafka class names such as `JsonSerializer` and `JsonDeserializer` with their `JacksonJson*` equivalents in Java code and in Spring Boot configuration values, including `json-producer.value-serializer` in `application.yml`.

After Arconia's Boot upgrade, the composite removes the direct Maven dependencies `org.springframework.boot:spring-boot-starter-zipkin` and `org.springframework.boot:spring-boot-starter-zipkin-test` to avoid conflicts with OpenTelemetry.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateResilience4jSpringBoot4` replaces `resilience4j-spring-boot3` with `resilience4j-spring-boot4`, then excludes the old artifact from dependencies that bring it in transitively, including Spring Cloud Circuit Breaker. It uses `2.4.0` when the replacement has no managed version. For a service already on Spring Boot 4, activate this recipe directly with `io.github.arazei:rewrite-recipes:0.0.8` as the only recipe artifact. Verify the classpath with `mvn -s settings.xml dependency:tree -Dincludes=io.github.resilience4j:resilience4j-spring-boot3,io.github.resilience4j:resilience4j-spring-boot4` and start the application.

The composite converts JUnit 4 tests to Jupiter in modules that resolve `junit:junit` on the test classpath. This step runs before the Testcontainers and Spring Boot upgrades. To recover a test that was partially migrated without the legacy classpath, restore its original JUnit 4 imports, including `import org.junit.Test;` if that import was removed, and temporarily add `junit:junit:4.13.2` in test scope. Run the composite again with `runNoFork`. OpenRewrite uses the dependency to resolve the old types and removes it during the JUnit migration.

The Testcontainers migration supplies image arguments and upgrades artifact coordinates before Arconia renames the old types. After OpenRewrite replaces `DockerComposeContainer` with `ComposeContainer`, the composite removes its type arguments and constructor diamond.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateWireMockSpringBoot` converts `@AutoConfigureWireMock` before the Arconia upgrade. It preserves custom `stubs` locations, including `classpath*:wiremock/**/*.json`, through a WireMock mappings loader. It uses `wiremock-spring-boot:4.4.3` or a newer resolved version for Spring Boot 4.1's Jetty line. The `files` attribute can identify one literal `classpath:` or `file:` root. An unsupported `files` value fails the migration and identifies the source file for review.

For a service already migrated to Boot 4 with `@EnableWireMock(stubs = ...)`, use `rewrite:runNoFork` with this recipe as `rewrite.activeRecipes` and `io.github.arazei:rewrite-recipes:0.0.8` as the only recipe artifact. Then run `mvn clean verify` with the service's usual Maven settings and profiles.

`io.github.arazei.rewrite.recipes.migration.boot4.RestoreSpringdocForOpenApi` runs after the MyRaif BOM migration. It reads the Maven OpenAPI Generator configuration for non-reactive Spring Boot 4 server generation with Springdoc. If the required MVC starter is missing from the compile classpath, it declares Springdoc directly and uses compatible Maven dependency management or Springdoc `3.2.1`. It preserves the previously resolved MVC starter when possible and defaults to the UI starter for Springdoc generation with Swagger UI enabled. Select this recipe by name with this project's JAR to repair an already migrated service that lost Springdoc.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateSwaggerDependencies` runs after Springdoc restoration. It migrates `swagger-core-jakarta`, `swagger-models-jakarta`, and `swagger-annotations-jakarta` in that order. A module that declares only the legacy annotations can use Swagger 3 from effective dependency management or a resolved Swagger 3 artifact. The recipe aligns the annotation version with resolved Swagger Core 3, drops redundant declarations for Core and Models, and excludes transitive Jakarta duplicates after their replacements resolve. `AlignSwaggerAnnotations` is available for annotation-only cleanup.

`io.github.arazei.rewrite.recipes.migration.boot4.DeclareHttpClientsApiDependencies` inspects main Java sources in the Maven artifact `myraif-http-clients-starter`. It declares the API dependencies used there, including `jackson-databind` for `tools.jackson.databind` types and `jackson-annotations` for `com.fasterxml.jackson.annotation` types. It uses compatible effective dependency management or a compatible resolved version. The `UnresolvedApiDependencies` data table lists dependencies for which Maven could not establish a replacement. Export it with `-Drewrite.exportDatatables=true`.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateCompanyDependencies` imports `ua.raiffeisen.myraif:myraif-platform-dependencies` at `4.1.3-v.2`. It uses either `myraif.platform.dependencies.version` or `myraif-platform-dependencies.version`, preferring the property already referenced by the BOM, then a property already declared in the POM. If both or neither are declared and the BOM does not reference either, it uses `myraif.platform.dependencies.version`. It always moves the direct `ua.aval.myraif:myraif-bff-error-handling-lib` declaration to `ua.raiffeisen.myraif`. For direct dependencies under either group ID prefix, it removes explicit versions only when the resolved MyRaif BOM manages that dependency type and classifier. If an unchanged dependency loses its managed version during the upgrade, the recipe restores the version from the original Maven model. The composite's final Maven step moves that version into dependency management. To run this step on its own, select its recipe name and pass `io.github.arazei:rewrite-recipes:0.0.8` as the only recipe artifact.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateCompanyJavaApi` updates imports and references to `ErrorCode`, `MyRaifException`, `CurrentUserContext`, and `DeviceFingerprint` to their new MyRaif Common API packages. It also replaces `RaiffeisenFeignException` with `WrapperFeignException` in both the import and Java type usages, without adapting constructor or method arguments. To preview just this step, run:

```bash
mvn -s settings.xml org.openrewrite.maven:rewrite-maven-plugin:6.46.1:dryRun \
  -Drewrite.recipeArtifactCoordinates=io.github.arazei:rewrite-recipes:0.0.8 \
  -Drewrite.activeRecipes=io.github.arazei.rewrite.recipes.migration.boot4.MigrateCompanyJavaApi \
  -Drewrite.failOnInvalidActiveRecipes=true
```

Run the Java API migration on the original service while Maven can still resolve the old types. The composite updates the POM and Java sources in the same patch, but Java is parsed against the original classpath. After applying the composite patch, run `mvn -s settings.xml verify` to check that the new libraries resolve and the existing calls compile against the replacement API.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateSpringBootDockerfile` replaces the image in every `FROM` in files named `Dockerfile` with `harbor.shared.avalaunch.rbua/infra-resources/eclipse-temurin-base-image:25-jre-ubi10-minimal`, including `FROM` references to earlier stages. It preserves `--platform` and `AS` aliases and adds `WORKDIR /app` immediately after `FROM` only when that stage has no `WORKDIR`. To run just this step, use its recipe name and `io.github.arazei:rewrite-recipes:0.0.8` as the only recipe artifact, omit `rewrite.configLocation`, and keep the Dockerfile mask. Reinstall the recipe JAR to pick up changes to this step.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateSpringBootLayeredDockerfile` migrates the legacy `layertools` layout by renaming the builder JAR to `application.jar`, extracting with `jarmode=tools` into `extracted`, updating all four layer copies, and changing the exec-form `ENTRYPOINT` to `-jar application.jar` with the original JVM options. If a Dockerfile already uses `jarmode=tools` to extract and copy all four layers, the recipe uses the existing JAR filename. It removes `--launcher` from commands such as `extract --layers --launcher --destination . --force` when it can migrate the `ENTRYPOINT` for each stage that copies those layers. The `application` layer then contains the JAR that the runtime launches.

Each stage can declare its own absolute `WORKDIR` or use the `/app` default supplied by the preceding recipe. An absolute `COPY` destination can match the runtime `WORKDIR` even when it is declared after the copies. A layer source such as `/${BUILDER_DIR}/dependencies/` is supported when a single `ARG BUILDER_DIR` with a matching literal default is declared in the receiving stage before the copies.

`io.github.arazei.rewrite.recipes.migration.boot4.MigrateGitHubWorkflows` updates `.github/workflows/*.yml` and `.github/workflows/*.yaml`. It replaces `image` values starting with `harbor.shared.avalaunch.rbua/infra-resources/maven-` with `harbor.shared.avalaunch.rbua/infra-resources/maven-3.10:25`. When a mapping contains both a `tool` starting with `maven-` and a scalar `version`, it sets them to `maven-3.10` and `25`. For a standalone preview, use this recipe name in the Java API preview command above.

`io.github.arazei.rewrite.recipes.migration.boot4.RemoveLegacyClasses` removes direct and indirect subclasses of `ua.aval.myraif.error.advice.GeneralAdvice` and `ua.aval.myraif.error.advice.WebExceptionHandler`. It keeps subclasses referenced by surviving Java code, including tests, and explains why in the `RemoveLegacyClasses$RetainedClasses` data table (`-Drewrite.exportDatatables=true`). Review the patch while the old types are still available on the classpath: the recipe relies on Java type attribution and does not inspect configuration or reflective string references.

`io.github.arazei.rewrite.recipes.migration.boot4.ConfigureApplicationProperties` sets `management.opentelemetry.tracing.export.otlp.transport` to `GRPC` and `management.otlp.metrics.export.enabled` to the YAML boolean `false` in the base document of existing `src/main/resources/application.yml` files. It adds missing keys and updates existing nested or dotted keys in place; profile documents and separate profile files are left untouched.

The final Maven step, `io.github.arazei.rewrite.recipes.migration.boot4.ManageUnmanagedDependencies`, uses the effective model after the BOM migration. For each direct dependency with an explicit version and no existing management entry, it adds dependency management in the same POM and moves the version into a property. It reuses existing version references and preserves explicit overrides for dependencies covered by the current POM or a parent. Use the recipe name with this project's JAR to run this step on its own.

### Finish an existing Spring Boot 4 migration

`MigrateSpringOpenApiGenerator` also runs on its own. It upgrades `openapi-generator-maven-plugin` to `7.28.0` when the declared version is older, reusing the version property when it is declared in the same POM. It enables `useSpringBoot4` and `useJackson3` for `spring` configurations. Generator `7.20.0` introduced those options, and `7.22.0` allowed them together with `openApiNullable`. [OpenAPI Generator 7.20.0 source](https://github.com/OpenAPITools/openapi-generator/blob/v7.20.0/modules/openapi-generator/src/main/java/org/openapitools/codegen/languages/SpringCodegen.java) · [Support for `openApiNullable` with Jackson 3](https://github.com/OpenAPITools/openapi-generator/pull/23331)

When Maven resolves OpenAPI Generator `7.28.0` or later, the same recipe adds `useJspecify=true` to Spring generation if `configOptions` does not already specify it. An inherited setting or a Maven property reference also takes precedence. [OpenAPI Generator Spring configuration](https://openapi-generator.tech/docs/generators/spring/)

From the service root, preview the generator change with Maven and the service's usual settings file.

```bash
mvn -s settings.xml org.openrewrite.maven:rewrite-maven-plugin:6.46.1:dryRunNoFork \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:6.37.1 \
  -Drewrite.activeRecipes=io.github.arazei.rewrite.recipes.migration.boot4.MigrateSpringOpenApiGenerator \
  '-Drewrite.configLocation=/path/to/openrewrite/examples/migration-boot4.yml' \
  -Drewrite.failOnInvalidActiveRecipes=true
```

Use the same `io.github.arazei.rewrite.recipes.migration.boot4.` prefix to select any applicable cleanup recipe in `rewrite.activeRecipes`. For `RemoveLegacySwaggerCore`, install this project's JAR and add `io.github.arazei:rewrite-recipes:0.0.8` to `rewrite.recipeArtifactCoordinates`.

| Recipe | When to use it |
| --- | --- |
| `RemoveLegacySwaggerCore` | The POM already resolves `io.swagger.core.v3:swagger-core` 3.x on the compile classpath, for example via Springdoc 3.2.1. The recipe removes the direct and managed `swagger-core-jakarta` entries and removes `swagger-core.version` if unused. Check custom Swagger mapper code against the Swagger Core 3 API. [Springdoc 3.2.1 release notes](https://github.com/springdoc/springdoc-openapi/releases/tag/v3.2.1) |
| `RemoveFeignJackson` | The service uses another codec. If the service uses the Jackson codec explicitly, migrate the dependency and codec classes to `feign-jackson3` at the resolved `feign-core` version. [OpenFeign Jackson 3 codec](https://github.com/OpenFeign/feign/tree/master/jackson3) |
| `RemoveDirectSpringWeb` | The module declares `spring-boot-starter-webmvc` and the starter supplies `spring-web` with the required scope. |
| `RemoveSpringBootPropertiesMigrator` | The service's configuration migration is complete. |

Review `target/rewrite/rewrite.patch`, apply the selected recipes with `runNoFork`, and run `mvn -s settings.xml clean verify` to regenerate and compile the sources. Check the resolved dependencies with the same settings and profiles used for the build.

```bash
mvn -s settings.xml dependency:tree \
  '-Dincludes=org.openapitools:jackson-databind-nullable,org.springdoc:*,io.swagger.core.v3:*,org.springframework.cloud:*,io.github.openfeign:*,org.springframework:spring-web,tools.jackson.core:jackson-databind,com.fasterxml.jackson.core:jackson-databind'
mvn -s settings.xml help:effective-pom -Dverbose -Doutput=target/effective-pom.xml
```

For generated models using `JsonNullable` with Jackson 3, confirm that the service resolves `jackson-databind-nullable` 0.2.10 or later and that its mapper uses `JsonNullableJackson3Module`. If generation uses `openApiNullableUsePresent`, check for 0.2.13 or later. Use the effective POM to trace the nullable and Feign versions to their BOM. Springdoc lists 3.2.1 as compatible with Boot 4.1.x, and Spring Cloud 2025.1 supports Boot 4.1.x starting with 2025.1.2. [Jackson 3 support](https://github.com/OpenAPITools/jackson-databind-nullable/pull/117) · [`@Present` support](https://github.com/OpenAPITools/jackson-databind-nullable/releases/tag/v0.2.13) · [Springdoc compatibility matrix](https://springdoc.org/#what-is-the-compatibility-matrix-of-springdoc-openapi-with-spring-boot) · [Spring Cloud compatibility matrix](https://spring.io/projects/spring-cloud#overview)

## Applicability conditions

- Each Maven module is checked independently. The regular JAR `org.apache.avro:avro:1.12.2` must be present on the compile and runtime classpaths. Transitive dependencies and versions from dependency management are supported. Other versions, including 1.11.5 and 1.12.1, are skipped.
- There must be exactly one top-level class annotated with `@SpringBootApplication` in `src/main/java`. Its name can be arbitrary. The base package is taken from the Java declaration.
- The recipe searches for record, enum, and fixed definitions in `.avsc` files under `src/` in each module, including `src/avro`, `src/main/avro`, and arbitrary subdirectories. It also supports the production `sourceDirectory` configured in `avro-maven-plugin` and recognizes Java models annotated with `@AvroGenerated`. Trusted packages are derived from confirmed namespaces. The `src/test`, `src/it`, and `src/testFixtures` directories are excluded.
- The result is `com.example.orders.config.AvroTrustInitializer` and its registration in `src/main/resources/META-INF/spring.factories`. The initializer extends Avro's existing global predicate with exact checks for all discovered model packages and any explicitly configured packages or prefixes.
- Existing registrations and comments are preserved. For a previously generated class, the recipe updates the package list and restores the registration if needed. A different implementation in the target class, a duplicate initializer key, or an ambiguous application causes the module to be skipped. Comparisons with the expected source account for CRLF/LF differences and surrounding whitespace. Other user modifications are treated as conflicts.
- Skip reasons are exported to the `ConfigureAvroTrust$Decisions` table in the plugin's report directory when `-Drewrite.exportDatatables=true` is set. The recipe project and target service use separate POM files. The recipe does not change the service's dependencies.

## Verification

`mvn clean verify` builds the JAR and runs the unit tests. Testing the installed JAR against a real multi-module project requires Maven, a JDK, Python 3, and Git:

```bash
mvn clean install
python3 src/it/verify.py
python3 src/it/verify_wiremock.py
# On JDK 25, you can test a service targeting Java 25 bytecode:
python3 src/it/verify.py --release 25
```

The script creates a separate temporary Maven project and compares the contents of all source files before and after two recipe runs. In one service, Avro is a transitive dependency and `avro-maven-plugin` generates the model. The test starts Spring Boot 4.1.2, verifies both registrations, and decodes a binary event into the generated class, checking a field value. A second eligible module uses a different application package and a model annotated with `@AvroGenerated`. The remaining modules verify that the recipe skips old versions, unsupported scopes, dependencies declared only in dependency management, schemas found only in test directories, source conflicts, and modules with two application classes. An additional scenario runs the recipe without a mask in a Maven project nested inside a Git repository. It checks two namespaces (including one from a custom `sourceDirectory`), skips test and excluded schemas, and updates an existing initializer.

The WireMock check runs the Boot 4 composite on a temporary Spring Boot 3 service, then recompiles and tests the result. It also checks repair of the partially migrated annotation and verifies both classpath stub loading and default WireMock response files over HTTP.

## Adding trusted packages

The recipe always adds exact checks for discovered Avro model packages. To add another exact package, set `trustedPackage` in a declarative recipe, as shown in [the exact-package example](examples/avro-trust-exact-package.yml).

To trust whole package hierarchies, run this from the root of the target project. Replace `/path/to/openrewrite` with the path to this repository:

```bash
mvn org.openrewrite.maven:rewrite-maven-plugin:6.25.0:dryRunNoFork \
  -Drewrite.recipeArtifactCoordinates=io.github.arazei:rewrite-recipes:0.0.8 \
  -Drewrite.activeRecipes=io.github.arazei.rewrite.recipes.ConfigureAvroTrustByPrefix \
  '-Drewrite.configLocation=/path/to/openrewrite/examples/avro-trust-prefixes.yml'
```

The active recipe is the `name:` in [the YAML file](examples/avro-trust-prefixes.yml). Set `trustedPackagePrefixes` to a non-empty list of Java package names (no wildcards or trailing dots). Both options can be set together under the same `ConfigureAvroTrust` entry. To apply the changes, use `runNoFork` instead of `dryRunNoFork`.

Explicit packages and prefixes are added even when the module has no discovered models, provided it meets the Spring Boot and Avro requirements above. A prefix trusts **all classes** in the named package and its subpackages, including classes from dependencies and classes without `@AvroGenerated`.
