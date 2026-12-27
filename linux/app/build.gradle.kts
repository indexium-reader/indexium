import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
	kotlin("jvm")
	kotlin("plugin.compose")
	id("org.jetbrains.compose")
}

kotlin { jvmToolchain(21) }

// The app is built on the kind of processor it is for: a PC, or a 64-bit ARM such as a Raspberry Pi.
val arm = System.getProperty("os.arch") == "aarch64"
val target = if (arm) "linux-arm64" else "linux-x64"

dependencies {
	implementation(project(":core"))
	implementation("org.jetbrains.compose.desktop:desktop-jvm-$target:1.13.0")
	implementation("org.jetbrains.compose.material3:material3:1.13.0")
	// The look of the file window on systems without GTK, such as WSL.
	implementation("com.formdev:flatlaf:3.7.2")
	// Reading pictures from the X11 clipboard.
	implementation("net.java.dev.jna:jna:5.17.0")
	// Pen pressure through X11. The app must keep working when it can't load.
	implementation("org.lecturestudio.stylus:stylus-awt:0.3.0")
	// There is no ARM version of its native part, so pens draw at one width there.
	if (!arm) runtimeOnly("org.lecturestudio.stylus:stylus:0.3.0:linux-x86_64")
}

val nativeOut = rootProject.file("native/out")

// Goes into the packaged app's "resources" folder.
val packagedResources = tasks.register<Sync>("packagedResources") {
	dependsOn(":buildMupdf")
	into(layout.buildDirectory.dir("packaged"))
	into(target) {
		from(nativeOut) { include("libmupdf_java64.so", "MUPDF-COPYING") }
		from(rootProject.file("COPYING"))
	}
}

compose.desktop {
	application {
		mainClass = "com.indexium.linux.app.MainKt"
		// The packager replaces $APPDIR with the folder it installs to.
		jvmArgs("-Djava.library.path=\$APPDIR/resources", "-Xmx1g")
		nativeDistributions {
			packageName = "indexium"
			packageVersion = "0.4.1"
			targetFormats(TargetFormat.AppImage)
			appResourcesRootDir.set(layout.dir(packagedResources.map { it.destinationDir }))
			modules("jdk.unsupported")
		}
	}
}

tasks.withType<JavaExec>().configureEach {
	// Later arguments win, so this replaces the packaged path when running from Gradle.
	doFirst { jvmArgs("-Djava.library.path=$nativeOut") }
}
