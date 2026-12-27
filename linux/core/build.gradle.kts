plugins { kotlin("jvm") }

kotlin { jvmToolchain(21) }

dependencies {
	api(files(rootProject.file("native/out/libmupdf.jar")).builtBy(":buildMupdf"))
	// The Android app stores its details as JSON through this same API.
	api("org.json:json:20250517")
	testImplementation(kotlin("test"))
}

tasks.test {
	useJUnitPlatform()
	dependsOn(":buildMupdf")
	systemProperty("java.library.path", rootProject.file("native/out").path)
	systemProperty("testdata", rootProject.file("testdata").path)
}
