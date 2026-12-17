package dev.dashaun.advisor.verifyloop.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

class JarInspectorTest {

	private final JarInspector inspector = new JarInspector();

	@Test
	void a_boot_jar_is_recognised_by_its_manifest(@TempDir Path tmp) throws IOException {
		Path jar = bootJar(tmp.resolve("app.jar"), 69);
		assertThat(inspector.isExecutableBootJar(jar)).isTrue();
	}

	@Test
	void a_plain_library_jar_is_not(@TempDir Path tmp) throws IOException {
		Path jar = tmp.resolve("lib.jar");
		Manifest mf = new Manifest();
		mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), mf)) {
			out.putNextEntry(new JarEntry("com/example/Thing.class"));
			out.write(classFile(61));
		}
		assertThat(inspector.isExecutableBootJar(jar)).isFalse();
	}

	/**
	 * 69 is Java 25, and it is the number that made the first real deployment crash: the
	 * buildpack's default JRE 17 reads up to 61.
	 */
	@Test
	void the_class_file_version_gives_the_required_java_release(@TempDir Path tmp) throws IOException {
		assertThat(inspector.requiredJavaVersion(bootJar(tmp.resolve("j25.jar"), 69))).contains(25);
		assertThat(inspector.requiredJavaVersion(bootJar(tmp.resolve("j17.jar"), 61))).contains(17);
	}

	/**
	 * Bundled dependencies are not the application, and one of them compiled for a newer
	 * release is that dependency's problem - not a reason to demand a newer JRE for
	 * everything.
	 */
	@Test
	void classes_under_boot_inf_lib_are_ignored(@TempDir Path tmp) throws IOException {
		Path jar = tmp.resolve("mixed.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), bootManifest())) {
			out.putNextEntry(new JarEntry("BOOT-INF/classes/com/example/App.class"));
			out.write(classFile(61));
			out.putNextEntry(new JarEntry("BOOT-INF/lib/future.jar"));
			out.write(classFile(69));
		}
		assertThat(inspector.requiredJavaVersion(jar)).contains(17);
	}

	/**
	 * module-info can be compiled to a different release than the rest of the sources, so
	 * reading it would report a version the application does not actually need.
	 */
	@Test
	void module_info_does_not_decide_the_version(@TempDir Path tmp) throws IOException {
		Path jar = tmp.resolve("modular.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), bootManifest())) {
			out.putNextEntry(new JarEntry("BOOT-INF/classes/module-info.class"));
			out.write(classFile(69));
			out.putNextEntry(new JarEntry("BOOT-INF/classes/com/example/App.class"));
			out.write(classFile(61));
		}
		assertThat(inspector.requiredJavaVersion(jar)).contains(17);
	}

	/**
	 * Better to leave the buildpack's default alone than to guess: an unreadable jar is
	 * already a problem, and inventing a JRE version would add a second one.
	 */
	@Test
	void a_jar_with_no_application_classes_reports_nothing(@TempDir Path tmp) throws IOException {
		Path jar = tmp.resolve("empty.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), bootManifest())) {
			out.putNextEntry(new JarEntry("BOOT-INF/classes/application.yml"));
			out.write("a: b".getBytes());
		}
		assertThat(inspector.requiredJavaVersion(jar)).isEmpty();
	}

	private static Path bootJar(Path jar, int major) throws IOException {
		try (OutputStream os = Files.newOutputStream(jar);
				JarOutputStream out = new JarOutputStream(os, bootManifest())) {
			out.putNextEntry(new JarEntry("BOOT-INF/classes/com/example/App.class"));
			out.write(classFile(major));
		}
		return jar;
	}

	private static Manifest bootManifest() {
		Manifest mf = new Manifest();
		Attributes a = mf.getMainAttributes();
		a.put(Attributes.Name.MANIFEST_VERSION, "1.0");
		a.putValue("Main-Class", "org.springframework.boot.loader.launch.JarLauncher");
		a.putValue("Spring-Boot-Version", "4.1.0");
		// Deliberately disagrees with the class file: a jar built on JDK 25 targeting an
		// older release reports 25 here and runs fine on the older runtime.
		a.putValue("Build-Jdk-Spec", "25");
		return mf;
	}

	private static byte[] classFile(int major) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		DataOutputStream data = new DataOutputStream(bytes);
		data.writeInt(0xCAFEBABE);
		data.writeShort(0);
		data.writeShort(major);
		data.writeShort(0);
		return bytes.toByteArray();
	}

}
