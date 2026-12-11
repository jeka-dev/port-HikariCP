import aQute.bnd.osgi.Builder;
import aQute.bnd.osgi.Jar;
import dev.jeka.core.api.java.JkJavaProcess;
import dev.jeka.core.api.project.JkProject;
import dev.jeka.core.api.testing.JkTestProcessor;
import dev.jeka.core.api.utils.JkUtilsPath;
import dev.jeka.core.tool.JkDoc;
import dev.jeka.core.tool.JkPostInit;
import dev.jeka.core.tool.KBean;
import dev.jeka.core.tool.builtins.project.ProjectKBean;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What jeka.properties and jeka.project.deps cannot express for HikariCP:
 * <ul>
 *   <li>module-info.java: dependencies must be on the module path (JeKa only uses the class path);</li>
 *   <li>Javassist proxy classes generated after compilation (exec-maven-plugin in pom.xml);</li>
 *   <li>the OSGi manifest (maven-bundle-plugin in pom.xml), computed here with bndlib.</li>
 * </ul>
 */
@JkDoc("HikariCP specific build steps: module path, proxy generation, OSGi manifest.")
class HikariBuild extends KBean {

    @JkPostInit(required = true)
    private void postInit(ProjectKBean projectKBean) {
        JkProject project = projectKBean.project;

        // JPMS: javac only finds the modules required by module-info.java on the module path
        project.compilation.preCompileActions.append("module-path", () ->
                project.compilation.addJavaCompilerOptions("--module-path",
                        toPath(project.compilation.resolveDependenciesAsFiles())));

        project.compilation.postCompileActions.append("generate-javassist-proxies",
                () -> generateProxies(project));

        // Surefire only runs classes named *Test, Test*, *Tests, *TestCase (RampUpDown is not meant to run)
        project.test.selection.addIncludeMavenPatterns();

        // The OSGi test loads 'target/classes' as a bundle: it only works with Maven's layout
        project.test.selection.addExcludePatterns(".*OSGiBundleTest");

        // Surefire runs each test class in a new JVM (reuseForks=false); JeKa runs them all in one.
        // HikariConfigTest needs the Log4j configuration untouched by other tests: it runs in its own JVM.
        project.test.selection.addExcludePatterns(".*HikariConfigTest");
        project.test.postActions.append("isolated-tests", () -> {
            JkTestProcessor processor = project.test.createDefaultProcessor();
            processor.engineBehavior.setLegacyReportDir(project.getOutputDir().resolve("test-report-isolated"));
            processor.runMatchingPatterns(".*HikariConfigTest").assertSuccess();
        });

        project.pack.manifestCustomizer.append("osgi-manifest", manifest -> {
            Manifest osgi = osgiManifest(project);
            osgi.getMainAttributes().forEach((key, value) ->
                    manifest.addMainAttribute((Attributes.Name) key, (String) value));
        });
    }

    // Same as exec-maven-plugin: 'java -cp classes:deps JavassistProxyFactory <basedir>'.
    // The generator writes into '<arg>/target/classes', so it runs on a temp dir copied back to the class dir.
    private static void generateProxies(JkProject project) {
        Path classDir = project.compilation.layout.resolveClassDir();
        Path workDir = project.getOutputDir().resolve("javassist-proxies");
        JkUtilsPath.deleteQuietly(workDir, false);
        List<Path> cp = new ArrayList<>();
        cp.add(classDir);
        cp.addAll(project.compilation.resolveDependenciesAsFiles());
        JkJavaProcess.ofJava("com.zaxxer.hikari.util.JavassistProxyFactory")
                .setClasspath(cp)
                .addParams(workDir.toAbsolutePath().toString())
                .setInheritIO(true)
                .exec();
        Path generated = workDir.resolve("target/classes");
        try (Stream<Path> files = Files.walk(generated)) {
            for (Path file : files.filter(Files::isRegularFile).collect(Collectors.toList())) {
                Path target = classDir.resolve(generated.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Instructions copied from the maven-bundle-plugin configuration of pom.xml
    private static Manifest osgiManifest(JkProject project) {
        Map<String, String> instructions = Map.ofEntries(
                Map.entry("Bundle-SymbolicName", "com.zaxxer.HikariCP"),
                Map.entry("Bundle-Name", "HikariCP"),
                Map.entry("Bundle-Version", project.getVersion().getValue().replace('-', '.')),
                Map.entry("Bundle-Description", "Ultimate JDBC Connection Pool"),
                Map.entry("Bundle-DocURL", "https://github.com/brettwooldridge"),
                Map.entry("Bundle-Vendor", "Zaxxer.com"),
                Map.entry("Bundle-License", "https://www.apache.org/licenses/LICENSE-2.0.txt"),
                Map.entry("Automatic-Module-Name", "com.zaxxer.hikari"),
                Map.entry("Export-Package", "com.zaxxer.hikari, com.zaxxer.hikari.hibernate, "
                        + "com.zaxxer.hikari.metrics, com.zaxxer.hikari.metrics.dropwizard, "
                        + "com.zaxxer.hikari.metrics.micrometer, com.zaxxer.hikari.metrics.prometheus"),
                Map.entry("Private-Package", "com.zaxxer.hikari.*"),
                Map.entry("-exportcontents", "com.zaxxer.hikari.pool, com.zaxxer.hikari.util"),
                Map.entry("Import-Package", "javax.management, javax.naming, javax.naming.spi, javax.sql, "
                        + "javax.sql.rowset, javax.sql.rowset.serial, javax.sql.rowset.spi, "
                        + "com.codahale.metrics;resolution:=optional, "
                        + "com.codahale.metrics.health;resolution:=optional, "
                        + "io.dropwizard.metrics5;resolution:=optional, "
                        + "io.micrometer.core.instrument;resolution:=optional, "
                        + "org.slf4j;version=\"[1.6,2)\", "
                        + "org.hibernate;resolution:=optional, "
                        + "org.hibernate.cfg;resolution:=optional, "
                        + "org.hibernate.engine.jdbc.connections.spi;resolution:=optional, "
                        + "org.hibernate.service;resolution:=optional, "
                        + "org.hibernate.service.spi;resolution:=optional"),
                Map.entry("DynamicImport-Package", "*"),
                Map.entry("-removeheaders", "Private-Package, Include-Resource"));  // as maven-bundle-plugin
        try (Builder builder = new Builder()) {
            instructions.forEach(builder::setProperty);
            builder.addClasspath(project.compilation.layout.resolveClassDir().toFile());
            for (Path dep : project.compilation.resolveDependenciesAsFiles()) {
                builder.addClasspath(dep.toFile());
            }
            Jar jar = builder.build();
            if (!builder.isOk()) {
                throw new IllegalStateException("bnd failed: " + builder.getErrors());
            }
            builder.getWarnings().forEach(w -> System.out.println("bnd warning: " + w));
            return jar.getManifest();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toPath(List<Path> paths) {
        return paths.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
    }
}
