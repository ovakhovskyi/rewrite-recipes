"""Migrate and test Spring Cloud Contract WireMock in a temporary Maven project."""
import argparse
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]
EXAMPLES = PROJECT / "examples"
BASE_TEST = Path("src/test/java/example/wiremock/AbstractIntegrationTest.java")
LEGACY = 'AutoConfigureWireMock(port = 0, stubs = "classpath*:wiremock/**/*.json")'
REPAIR = "io.github.arazei.rewrite.recipes.migration.boot4.MigrateWireMockSpringBoot"


def seed_repository(repository, version):
    coordinates = repository / "io/github/arazei/rewrite-recipes" / version
    coordinates.mkdir(parents=True)
    jar = f"rewrite-recipes-{version}.jar"
    shutil.copyfile(PROJECT / "target" / jar, coordinates / jar)
    shutil.copyfile(PROJECT / "pom.xml", coordinates / f"rewrite-recipes-{version}.pom")

    # The full composite imports the company BOM. Keep the fixture BOM isolated from the user's Maven cache.
    platform = repository / "ua/raiffeisen/myraif/myraif-platform-dependencies/4.1.3-v.2"
    platform.mkdir(parents=True)
    (platform / "myraif-platform-dependencies-4.1.3-v.2.pom").write_text("""\
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>ua.raiffeisen.myraif</groupId>
    <artifactId>myraif-platform-dependencies</artifactId>
    <version>4.1.3-v.2</version>
    <packaging>pom</packaging>
</project>
""")


def verify(root, mvn):
    service = root / "service"
    shutil.copytree(HERE / "wiremock-service", service)
    command = shlex.split((EXAMPLES / "command.txt").read_text().replace("\\\n", ""))
    goal = next(arg for arg in command if arg.endswith(":runNoFork"))
    artifacts = next(arg for arg in command if arg.startswith("-Drewrite.recipeArtifactCoordinates="))
    recipe = next(coordinate for coordinate in artifacts.split("=", 1)[1].split(",")
                  if coordinate.startswith("io.github.arazei:rewrite-recipes:"))
    local_artifact = "-Drewrite.recipeArtifactCoordinates=" + recipe
    active = next(arg for arg in command if arg.startswith("-Drewrite.activeRecipes="))
    config = f"-Drewrite.configLocation={EXAMPLES / 'migration-boot4.yml'}"
    repository = root / "repository"
    seed_repository(repository, recipe.rsplit(":", 1)[1])
    args = [mvn, "-B", "-ntp", f"-Dmaven.repo.local={repository}"]

    def run(*options):
        subprocess.run([*args, *options], cwd=service, check=True)

    original = (service / BASE_TEST).read_text()
    run("-DfailIfNoTests=true", "clean", "verify")
    run(goal, artifacts, active, config, "-Drewrite.failOnInvalidActiveRecipes=true")
    migrated = (service / BASE_TEST).read_text()
    assert "@EnableWireMock(@ConfigureWireMock(" in migrated
    assert "AutoConfigureWireMock" not in migrated and "stubs =" not in migrated
    pom = service / "pom.xml"
    migrated_pom = pom.read_text()
    assert '<artifactId>wiremock-spring-boot</artifactId>' in migrated_pom
    assert '<artifactId>spring-cloud-contract-wiremock</artifactId>' not in migrated_pom
    run("-DfailIfNoTests=true", "clean", "verify")

    def repair():
        run(goal, local_artifact, f"-Drewrite.activeRecipes={REPAIR}", "-Drewrite.failOnInvalidActiveRecipes=true")

    broken = original.replace("org.springframework.cloud.contract.wiremock.AutoConfigureWireMock",
                              "org.wiremock.spring.EnableWireMock").replace(
        LEGACY, 'EnableWireMock(stubs = "classpath*:wiremock/**/*.json")')
    (service / BASE_TEST).write_text(broken)
    assert "<wiremock-spring-boot.version>4.4.3</wiremock-spring-boot.version>" in migrated_pom
    pom.write_text(migrated_pom.replace("<wiremock-spring-boot.version>4.4.3", "<wiremock-spring-boot.version>3.10.6"))
    repair()
    repaired = (service / BASE_TEST).read_text()
    assert "@EnableWireMock(@ConfigureWireMock(" in repaired and "stubs =" not in repaired
    run("-DfailIfNoTests=true", "clean", "verify")
    repair()
    assert (service / BASE_TEST).read_text() == repaired, "Repeat run changed the repaired test"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mvn", default="mvn", help="Maven executable or wrapper (absolute path or on PATH)")
    parser.add_argument("--workdir", type=Path, help="Keep the generated test service in a new directory")
    options = parser.parse_args()
    if options.workdir:
        options.workdir.mkdir(parents=True, exist_ok=False)
        verify(options.workdir.resolve(), options.mvn)
    else:
        with tempfile.TemporaryDirectory() as tmp:
            verify(Path(tmp), options.mvn)
