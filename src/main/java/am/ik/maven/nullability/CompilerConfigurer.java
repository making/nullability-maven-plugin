/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package am.ik.maven.nullability;

import java.util.Arrays;
import java.util.List;

import org.apache.maven.MavenExecutionException;
import org.apache.maven.model.Build;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * Modifies the {@code maven-compiler-plugin} configuration in a Maven project to enable
 * ErrorProne and NullAway.
 */
public final class CompilerConfigurer {

	private static final String COMPILER_PLUGIN_GROUP_ID = "org.apache.maven.plugins";

	private static final String COMPILER_PLUGIN_ARTIFACT_ID = "maven-compiler-plugin";

	private static final String ERROR_PRONE_GROUP_ID = "com.google.errorprone";

	private static final String ERROR_PRONE_ARTIFACT_ID = "error_prone_core";

	private static final String NULLAWAY_GROUP_ID = "com.uber.nullaway";

	private static final String NULLAWAY_ARTIFACT_ID = "nullaway";

	/**
	 * JVM module flags required by ErrorProne.
	 */
	private static final List<String> JVM_MODULE_FLAGS = List.of(
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
			"-J--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
			"-J--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
			"-J--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED");

	private CompilerConfigurer() {
	}

	/**
	 * Configures the maven-compiler-plugin for the given project.
	 * @param project the Maven project to configure
	 * @param config the nullability configuration
	 * @throws MavenExecutionException if maven-compiler-plugin is not declared
	 */
	public static void configure(MavenProject project, NullabilityConfiguration config) throws MavenExecutionException {
		if (!config.checking().isMainChecking()) {
			return;
		}
		Plugin compilerPlugin = findCompilerPlugin(project);

		// Configure at plugin level
		Xpp3Dom pluginConfig = getOrCreateConfiguration(compilerPlugin);
		applyBaseConfiguration(pluginConfig, config);
		configureMainCompilerArgs(pluginConfig, config);

		// Also configure at default-compile execution level to ensure Maven picks up
		// the changes (MojoExecutionConfigurator reads execution-level config first)
		configureDefaultCompileExecution(compilerPlugin, config);

		// Always configure default-testCompile too. Without it, the compile and
		// testCompile executions carry different configuration, which makes IDEs such as
		// IntelliJ IDEA import separate main and test modules.
		configureTestCompileExecution(compilerPlugin, config);
	}

	private static void applyBaseConfiguration(Xpp3Dom config, NullabilityConfiguration nullabilityConfig) {
		setChild(config, "fork", "true");
		configureAnnotationProcessorPaths(config, nullabilityConfig);
	}

	private static void configureMainCompilerArgs(Xpp3Dom config, NullabilityConfiguration nullabilityConfig) {
		Xpp3Dom compilerArgs = getOrCreateChild(config, "compilerArgs");
		addCompilerArgs(compilerArgs, false, nullabilityConfig);
	}

	private static void configureDefaultCompileExecution(Plugin compilerPlugin, NullabilityConfiguration config) {
		PluginExecution execution = findOrCreateExecution(compilerPlugin, "default-compile");
		Xpp3Dom execConfig = getOrCreateExecutionConfiguration(execution);
		applyBaseConfiguration(execConfig, config);
		Xpp3Dom compilerArgs = getOrCreateChild(execConfig, "compilerArgs");
		addCompilerArgs(compilerArgs, false, config);
	}

	private static void configureTestCompileExecution(Plugin compilerPlugin, NullabilityConfiguration config) {
		PluginExecution execution = findOrCreateExecution(compilerPlugin, "default-testCompile");
		Xpp3Dom execConfig = getOrCreateExecutionConfiguration(execution);
		applyBaseConfiguration(execConfig, config);
		Xpp3Dom compilerArgs = getOrCreateChild(execConfig, "compilerArgs");
		// Without test checking, the test compilation gets the same arguments as the main
		// one: the excluded paths keep the test sources out of the check
		addCompilerArgs(compilerArgs, config.checking().isTestChecking(), config);
	}

	private static void addCompilerArgs(Xpp3Dom compilerArgs, boolean forTests,
			NullabilityConfiguration nullabilityConfig) {
		addArgIfAbsent(compilerArgs, "-XDcompilePolicy=simple");
		addArgIfAbsent(compilerArgs, "--should-stop=ifError=FLOW");

		// Required for NullAway JSpecify mode on JDK 17.0.19+ and JDK 21.0.8+ (OpenJDK).
		// No-op on JDK 22+. See https://github.com/uber/NullAway/wiki/JSpecify-Support
		if (nullabilityConfig.jspecifyMode() && nullabilityConfig.addTypeAnnotationsToSymbol()) {
			addArgIfAbsent(compilerArgs, "-XDaddTypeAnnotationsToSymbol=true");
		}

		addOrMergeErrorProneArg(compilerArgs, forTests, nullabilityConfig);

		for (String flag : JVM_MODULE_FLAGS) {
			addArgIfAbsent(compilerArgs, flag);
		}
	}

	private static void addOrMergeErrorProneArg(Xpp3Dom compilerArgs, boolean forTests,
			NullabilityConfiguration config) {
		Xpp3Dom existingArg = findArgByPrefix(compilerArgs, "-Xplugin:ErrorProne");
		if (existingArg == null) {
			String errorProneArg = NullAwayArgsBuilder.build(forTests, config);
			addArgIfAbsent(compilerArgs, errorProneArg);
		}
		else {
			mergeNullAwayOptions(existingArg, forTests, config);
		}
	}

	private static void mergeNullAwayOptions(Xpp3Dom existingArg, boolean forTests, NullabilityConfiguration config) {
		String value = existingArg.getValue();
		StringBuilder sb = new StringBuilder(value);
		for (String option : NullAwayArgsBuilder.buildNullAwayOptions(forTests, config)) {
			String prefix = extractOptionPrefix(option);
			if (!value.contains(prefix)) {
				sb.append(" ").append(option);
			}
		}
		existingArg.setValue(sb.toString());
	}

	static String extractOptionPrefix(String option) {
		if (option.startsWith("-XepExcludedPaths:")) {
			return "-XepExcludedPaths:";
		}
		int equalsIndex = option.indexOf('=');
		if (equalsIndex >= 0) {
			return option.substring(0, equalsIndex + 1);
		}
		// For -Xep:Name:LEVEL patterns, use up to and including the second-to-last colon
		int lastColon = option.lastIndexOf(':');
		if (lastColon > 0) {
			return option.substring(0, lastColon + 1);
		}
		return option;
	}

	/**
	 * Finds an existing compiler argument starting with the given prefix. Every child
	 * element is inspected because {@code compilerArgs} is a plain list: the
	 * {@code maven-compiler-plugin} accepts any element name (commonly {@code <arg>}, but
	 * {@code <compilerArg>} is used as well) for its items.
	 * @param compilerArgs the {@code compilerArgs} element
	 * @param prefix the argument prefix to look for
	 * @return the matching element, or {@code null} if there is none
	 */
	private static Xpp3Dom findArgByPrefix(Xpp3Dom compilerArgs, String prefix) {
		for (Xpp3Dom child : compilerArgs.getChildren()) {
			if (child.getValue() != null && child.getValue().startsWith(prefix)) {
				return child;
			}
		}
		return null;
	}

	private static Plugin findCompilerPlugin(MavenProject project) throws MavenExecutionException {
		Build build = project.getBuild();
		if (build != null) {
			for (Plugin plugin : build.getPlugins()) {
				if (isCompilerPlugin(plugin)) {
					return plugin;
				}
			}
			// If not in build/plugins, check pluginManagement and create in build/plugins
			if (build.getPluginManagement() != null) {
				for (Plugin managedPlugin : build.getPluginManagement().getPlugins()) {
					if (isCompilerPlugin(managedPlugin)) {
						return managedPlugin;
					}
				}
			}
		}
		throw new MavenExecutionException(
				"[nullability] maven-compiler-plugin 3.5+ must be declared in <build><plugins> or"
						+ " <build><pluginManagement>. Maven's default lifecycle bindings use an old version"
						+ " (e.g., 3.1) that does not support annotationProcessorPaths.",
				project.getFile());
	}

	private static boolean isCompilerPlugin(Plugin plugin) {
		return COMPILER_PLUGIN_ARTIFACT_ID.equals(plugin.getArtifactId())
				&& (plugin.getGroupId() == null || COMPILER_PLUGIN_GROUP_ID.equals(plugin.getGroupId()));
	}

	private static Xpp3Dom getOrCreateConfiguration(Plugin plugin) {
		Object existing = plugin.getConfiguration();
		if (existing instanceof Xpp3Dom dom) {
			return dom;
		}
		Xpp3Dom config = new Xpp3Dom("configuration");
		plugin.setConfiguration(config);
		return config;
	}

	private static void configureAnnotationProcessorPaths(Xpp3Dom config, NullabilityConfiguration nullabilityConfig) {
		Xpp3Dom paths = getOrCreateChild(config, "annotationProcessorPaths");

		if (!hasAnnotationProcessorPath(paths, ERROR_PRONE_GROUP_ID, ERROR_PRONE_ARTIFACT_ID)) {
			paths.addChild(createPathElement(ERROR_PRONE_GROUP_ID, ERROR_PRONE_ARTIFACT_ID,
					nullabilityConfig.errorProneVersion()));
		}

		if (!hasAnnotationProcessorPath(paths, NULLAWAY_GROUP_ID, NULLAWAY_ARTIFACT_ID)) {
			paths.addChild(
					createPathElement(NULLAWAY_GROUP_ID, NULLAWAY_ARTIFACT_ID, nullabilityConfig.nullAwayVersion()));
		}
	}

	private static boolean hasAnnotationProcessorPath(Xpp3Dom paths, String groupId, String artifactId) {
		return Arrays.stream(paths.getChildren("path"))
			.anyMatch(path -> hasChildValue(path, "groupId", groupId) && hasChildValue(path, "artifactId", artifactId));
	}

	private static boolean hasChildValue(Xpp3Dom parent, String childName, String value) {
		Xpp3Dom child = parent.getChild(childName);
		return child != null && value.equals(child.getValue());
	}

	private static Xpp3Dom createPathElement(String groupId, String artifactId, String version) {
		Xpp3Dom path = new Xpp3Dom("path");
		setChild(path, "groupId", groupId);
		setChild(path, "artifactId", artifactId);
		setChild(path, "version", version);
		return path;
	}

	private static PluginExecution findOrCreateExecution(Plugin plugin, String executionId) {
		for (PluginExecution execution : plugin.getExecutions()) {
			if (executionId.equals(execution.getId())) {
				return execution;
			}
		}
		PluginExecution execution = new PluginExecution();
		execution.setId(executionId);
		plugin.addExecution(execution);
		return execution;
	}

	private static Xpp3Dom getOrCreateExecutionConfiguration(PluginExecution execution) {
		Object existing = execution.getConfiguration();
		if (existing instanceof Xpp3Dom dom) {
			return dom;
		}
		Xpp3Dom config = new Xpp3Dom("configuration");
		execution.setConfiguration(config);
		return config;
	}

	private static Xpp3Dom getOrCreateChild(Xpp3Dom parent, String name) {
		Xpp3Dom child = parent.getChild(name);
		if (child == null) {
			child = new Xpp3Dom(name);
			parent.addChild(child);
		}
		return child;
	}

	private static void addArgIfAbsent(Xpp3Dom compilerArgs, String value) {
		for (Xpp3Dom child : compilerArgs.getChildren()) {
			if (value.equals(child.getValue())) {
				return;
			}
		}
		Xpp3Dom arg = new Xpp3Dom("arg");
		arg.setValue(value);
		compilerArgs.addChild(arg);
	}

	private static void setChild(Xpp3Dom parent, String name, String value) {
		Xpp3Dom child = parent.getChild(name);
		if (child == null) {
			child = new Xpp3Dom(name);
			parent.addChild(child);
		}
		child.setValue(value);
	}

}
