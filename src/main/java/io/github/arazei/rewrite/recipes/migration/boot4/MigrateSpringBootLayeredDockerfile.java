package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextParser;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.arazei.rewrite.recipes.migration.boot4.MigrateSpringBootDockerfile.fromPattern;
import static io.github.arazei.rewrite.recipes.migration.boot4.MigrateSpringBootDockerfile.instructions;

public final class MigrateSpringBootLayeredDockerfile extends Recipe {
    private static final Pattern ALIAS = Pattern.compile("(?i)\\bAS[ \\t]+([\\w.-]+)[ \\t]*$");
    private static final Pattern JAR_COPY = Pattern.compile("(?i:^[ \\t]*COPY)[ \\t]+\\$\\{JAR_FILE}[ \\t]+(app\\.jar)[ \\t]*");
    private static final Pattern EXTRACT = Pattern.compile("(?i:^[ \\t]*RUN)[ \\t]+(java[ \\t]+-Djarmode=layertools[ \\t]+-jar[ \\t]+app\\.jar[ \\t]+extract)[ \\t]*");
    private static final Pattern TOOLS_EXTRACT = Pattern.compile("(?i:^[ \\t]*RUN)[ \\t]+java[ \\t]+-Djarmode=tools[ \\t]+-jar[ \\t]+" +
            "([\\w.-]+\\.jar)[ \\t]+extract(?=[ \\t]|$)");
    private static final Pattern EXTRACT_OPTION = Pattern.compile(
            "\\G[ \\t]+(?:(--layers|--launcher|--force)|--destination[ \\t]+(\\.|[\\w-][\\w.-]*)/?)(?=[ \\t]|$)");
    private static final String LAYER = "(dependencies|spring-boot-loader|snapshot-dependencies|application)";
    private static final String ABSOLUTE_DIRECTORY = "/(?:[\\w.-]+/)*[\\w.-]*";
    private static final Pattern LAYER_COPY = Pattern.compile("(?i:^[ \\t]*COPY)[ \\t]+--from=([\\w.-]+)[ \\t]+" +
            "(/(?:[^\\s\"/]+/)*)" + LAYER + "/[ \\t]+(\\./|" + ABSOLUTE_DIRECTORY + ")[ \\t]*");
    private static final Pattern COPY_FROM = Pattern.compile("(?i:^[ \\t]*COPY\\b).*?--from=([\\w.-]+)(?=\\s)", Pattern.DOTALL);
    private static final Pattern DIRECTORY_ARGUMENT = Pattern.compile("/\\$\\{([a-zA-Z_]\\w*)}/((?:[\\w.-]+/)*)");
    private static final Pattern WORKDIR = Pattern.compile("(?i)^[ \\t]*WORKDIR[ \\t]+");
    private static final Pattern WORKDIR_VALUE = Pattern.compile(WORKDIR.pattern() + "(" + ABSOLUTE_DIRECTORY + ")[ \\t]*");
    private static final Pattern ENTRYPOINT = Pattern.compile("(?i)^[ \\t]*ENTRYPOINT[ \\t]+");

    @Override
    public String getDisplayName() {
        return "Migrate Spring Boot layered Dockerfiles from layertools to tools";
    }

    @Override
    public String getDescription() {
        return "Migrate matching layered Dockerfiles to tools, including fixing runtime entrypoints for existing tools layouts, while retaining JVM arguments.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree visit(Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof SourceFile file) || !file.getSourcePath().endsWith("Dockerfile")) {
                    return tree;
                }
                PlainText text = PlainTextParser.convert(file);
                String original = text.getText();
                String updated = migrate(original);
                return original.equals(updated) ? tree : text.withText(updated);
            }
        };
    }

    private static String migrate(String text) {
        List<Stage> stages = new ArrayList<>();
        Stage stage = null;
        for (var instruction : instructions(text)) {
            Matcher from = fromPattern(instruction.escape()).matcher(instruction.text());
            if (from.find()) {
                Matcher alias = ALIAS.matcher(instruction.text().substring(from.end(2)));
                stage = new Stage(alias.find() ? alias.group(1) : null, new ArrayList<>());
                stages.add(stage);
            } else if (stage != null) {
                stage.body().add(instruction);
            }
        }

        List<Edit> edits = new ArrayList<>();
        for (int i = 0; i < stages.size(); i++) {
            Stage builder = stages.get(i);
            if (builder.alias() == null || stages.stream().filter(s -> builder.alias().equalsIgnoreCase(s.alias())).count() != 1) {
                continue;
            }
            WorkingDirectory builderDirectory = workingDirectory(builder);
            if (builderDirectory == null) {
                continue;
            }
            Edit jar = singleEdit(builder, JAR_COPY, "application.jar");
            Edit extract = singleEdit(builder, EXTRACT,
                    "java -Djarmode=tools -jar application.jar extract --layers --destination extracted");
            List<Stage> runtimes = stages.subList(i + 1, stages.size());
            if (jar == null || extract == null || jar.start() >= extract.start() || builderDirectory.start() >= jar.start()) {
                ToolsExtraction tools = toolsExtraction(builder, builderDirectory);
                if (tools != null) {
                    edits.addAll(tools.launcher() == null ? toolsEntrypoints(builder, builderDirectory, runtimes, tools) :
                            migrateLauncherLayout(builder, runtimes, tools.directory(), tools.jar(), "", List.of(tools.launcher())));
                }
                continue;
            }
            edits.addAll(migrateLauncherLayout(builder, runtimes, builderDirectory.path(), "application.jar", "extracted/",
                    List.of(jar, extract)));
        }

        StringBuilder updated = new StringBuilder(text);
        edits.sort(Comparator.comparingInt(Edit::start).reversed());
        for (Edit edit : edits) {
            updated.replace(edit.start(), edit.end(), edit.replacement());
        }
        return updated.toString();
    }

    private static List<Edit> migrateLauncherLayout(Stage builder, List<Stage> runtimes, String directory, String jar,
                                                    String newSubdirectory, List<Edit> builderEdits) {
        Pattern layerPath = Pattern.compile("(?:" + Pattern.quote(directory) + "|/\\$[^\\s\"/]+/(?:[^\\s\"/]+/)*)" +
                LAYER + "(?=/|[\"\\s]|$)");
        List<Edit> edits = new ArrayList<>();
        for (Stage runtime : runtimes) {
            WorkingDirectory runtimeDirectory = workingDirectory(runtime);
            Set<String> layers = new HashSet<>();
            for (var instruction : runtime.body()) {
                Matcher copy = LAYER_COPY.matcher(instruction.text());
                if (copy.matches() && builder.alias().equalsIgnoreCase(copy.group(1)) &&
                        directory.equals(resolveCopyDirectory(runtime, instruction.start(), copy.group(2))) &&
                        runtimeDirectory != null && runtimeDirectory.isCopyDestination(copy.group(4), instruction.start())) {
                    if (!layers.add(copy.group(3))) {
                        return List.of();
                    }
                    if (!newSubdirectory.isEmpty()) {
                        edits.add(edit(instruction, copy, 2, copy.group(2) + newSubdirectory));
                    }
                } else {
                    Matcher from = COPY_FROM.matcher(instruction.text());
                    if (from.find() && builder.alias().equalsIgnoreCase(from.group(1)) &&
                            layerPath.matcher(instruction.text()).find()) {
                        return List.of();
                    }
                }
            }
            if (!layers.isEmpty()) {
                Edit launch = entrypoint(runtime, jar);
                if (layers.size() != 4 || launch == null) {
                    return List.of();
                }
                edits.add(launch);
            }
        }
        if (!edits.isEmpty()) {
            edits.addAll(builderEdits);
        }
        return edits;
    }

    private static ToolsExtraction toolsExtraction(Stage builder, WorkingDirectory builderDirectory) {
        ToolsExtraction extraction = null;
        for (var instruction : builder.body()) {
            Matcher match = TOOLS_EXTRACT.matcher(instruction.text());
            if (!match.find()) {
                continue;
            }
            if (extraction != null || builderDirectory.start() >= instruction.start()) {
                return null;
            }
            extraction = parseToolsExtraction(instruction, match, builderDirectory.path());
            if (extraction == null) {
                return null;
            }
        }
        return extraction;
    }

    private static ToolsExtraction parseToolsExtraction(MigrateSpringBootDockerfile.Instruction instruction,
                                                        Matcher extract, String workingDirectory) {
        Matcher options = EXTRACT_OPTION.matcher(instruction.text()).region(extract.end(), instruction.text().length());
        Set<String> seen = new HashSet<>();
        String destination = null;
        Edit launcher = null;
        int end = extract.end();
        while (options.find()) {
            String flag = options.group(1);
            if (!seen.add(flag == null ? "--destination" : flag)) {
                return null;
            }
            if (flag == null) {
                destination = options.group(2);
            } else if ("--launcher".equals(flag)) {
                launcher = edit(instruction, options, 0, "");
            }
            end = options.end();
        }
        if (destination == null || !seen.contains("--layers") || !instruction.text().substring(end).isBlank() ||
                (".".equals(destination) && !seen.contains("--force"))) {
            return null;
        }
        String directory = ".".equals(destination) ? workingDirectory : workingDirectory + destination + "/";
        return new ToolsExtraction(extract.group(1), directory, launcher);
    }

    private static List<Edit> toolsEntrypoints(Stage builder, WorkingDirectory builderDirectory, List<Stage> runtimes,
                                               ToolsExtraction extraction) {
        Pattern layerDirectories = Pattern.compile(Pattern.quote(builderDirectory.path()) + "(?:[\\w.-]+/)?");
        List<Edit> edits = new ArrayList<>();
        for (Stage runtime : runtimes) {
            Edit launch = entrypoint(runtime, extraction.jar());
            WorkingDirectory runtimeDirectory = workingDirectory(runtime);
            if (launch == null || runtimeDirectory == null) {
                continue;
            }
            Set<String> layers = new HashSet<>();
            boolean matches = true;
            for (var instruction : runtime.body()) {
                Matcher copy = LAYER_COPY.matcher(instruction.text());
                if (!copy.matches()) {
                    continue;
                }
                String source = resolveCopyDirectory(runtime, instruction.start(), copy.group(2));
                if (source != null && !layerDirectories.matcher(source).matches()) {
                    continue;
                }
                if (!builder.alias().equalsIgnoreCase(copy.group(1)) || !extraction.directory().equals(source) ||
                        !runtimeDirectory.isCopyDestination(copy.group(4), instruction.start()) ||
                        !layers.add(copy.group(3))) {
                    matches = false;
                    break;
                }
            }
            if (matches && layers.size() == 4) {
                edits.add(launch);
            }
        }
        return edits;
    }

    private static WorkingDirectory workingDirectory(Stage stage) {
        var workdirs = stage.body().stream().filter(instruction -> WORKDIR.matcher(instruction.text()).find()).toList();
        if (workdirs.isEmpty()) {
            return new WorkingDirectory("/app/", -1);
        }
        var instruction = workdirs.getFirst();
        Matcher match = WORKDIR_VALUE.matcher(instruction.text());
        return workdirs.size() == 1 && match.matches() ?
                new WorkingDirectory(withTrailingSlash(match.group(1)), instruction.start()) : null;
    }

    private static String resolveCopyDirectory(Stage stage, int before, String path) {
        Matcher reference = DIRECTORY_ARGUMENT.matcher(path);
        if (!reference.matches()) {
            return path.contains("$") ? null : path;
        }

        String name = reference.group(1);
        Pattern defaultArgument = Pattern.compile("(?i:^[ \\t]*ARG)[ \\t]+" + name + "=([\\w.-]+(?:/[\\w.-]+)*/?)[ \\t]*");
        Pattern assignment = Pattern.compile("(?i:^[ \\t]*(?:ARG|ENV))[ \\t]+(?:.*[\\s\"'])?[\"']?" + name +
                "(?=[=\\s\"']|$)", Pattern.DOTALL);
        String directory = null;
        for (var instruction : stage.body()) {
            if (instruction.start() >= before) {
                break;
            }
            if (assignment.matcher(instruction.text()).find()) {
                Matcher argument = defaultArgument.matcher(instruction.text());
                if (directory != null || !argument.matches()) {
                    return null;
                }
                directory = withTrailingSlash("/" + argument.group(1)) + reference.group(2);
            }
        }
        return directory;
    }

    private static String withTrailingSlash(String path) {
        return path.endsWith("/") ? path : path + "/";
    }

    private static Edit singleEdit(Stage stage, Pattern pattern, String replacement) {
        Edit result = null;
        for (var instruction : stage.body()) {
            Matcher match = pattern.matcher(instruction.text());
            if (match.matches()) {
                if (result != null) {
                    return null;
                }
                result = edit(instruction, match, 1, replacement);
            }
        }
        return result;
    }

    private static Edit entrypoint(Stage stage, String jar) {
        var entries = stage.body().stream().filter(instruction -> ENTRYPOINT.matcher(instruction.text()).find()).toList();
        if (entries.size() != 1) {
            return null;
        }
        var instruction = entries.getFirst();
        String space = "(?:[ \\t]|" + Pattern.quote(String.valueOf(instruction.escape())) + "[ \\t]*\\R)*";
        String argument = "\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*\"";
        Matcher match = Pattern.compile("(?i:^[ \\t]*ENTRYPOINT)" + space + "\\[" + space + "\"java\"" + space + "," + space +
                "(?:" + argument + space + "," + space + ")*(\"org\\.springframework\\.boot\\.loader\\.launch\\.JarLauncher\")" +
                space + "\\][ \\t]*").matcher(instruction.text());
        return match.matches() ? edit(instruction, match, 1, "\"-jar\", \"" + jar + "\"") : null;
    }

    private static Edit edit(MigrateSpringBootDockerfile.Instruction instruction, Matcher match, int group, String replacement) {
        return new Edit(instruction.start() + match.start(group), instruction.start() + match.end(group), replacement);
    }

    private record Stage(String alias, List<MigrateSpringBootDockerfile.Instruction> body) {
    }

    private record WorkingDirectory(String path, int start) {
        boolean isCopyDestination(String destination, int copyStart) {
            return "./".equals(destination) ? start < copyStart : path.equals(withTrailingSlash(destination));
        }
    }

    private record ToolsExtraction(String jar, String directory, Edit launcher) {
    }

    private record Edit(int start, int end, String replacement) {
    }
}
