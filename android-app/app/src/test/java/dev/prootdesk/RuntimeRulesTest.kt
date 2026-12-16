package dev.prootdesk
import org.junit.Assert.*
import org.junit.Test
class RuntimeRulesTest {
 @Test fun inheritsImageCommand(){assertEquals(listOf("/entry","server","--foreground"),RuntimeRules.command(listOf("/entry"),listOf("server","--foreground"),null))}
 @Test fun overridePreservesEntrypointAndSpaces(){assertEquals(listOf("/entry","hello world",""),RuntimeRules.command(listOf("/entry"),listOf("old"),listOf("hello world","")))}
 @Test fun allowsDistrolessWithoutShell(){assertEquals(listOf("/app"),RuntimeRules.command(emptyList(),listOf("/app"),null))}
 @Test(expected=IllegalArgumentException::class) fun rejectsEmptyCommand(){RuntimeRules.command(emptyList(),emptyList(),null)}
 @Test fun envOverrideAndEmbeddedEquals(){val env=RuntimeRules.environment(listOf("A=old","TOKEN=x=y","PROOT_LOADER=/evil"),mapOf("A" to "new"));assertEquals("new",env["A"]);assertEquals("x=y",env["TOKEN"]);assertFalse(env.containsKey("PROOT_LOADER"));assertNotNull(env["PATH"])}
 @Test(expected=IllegalArgumentException::class) fun rejectsRuntimeOverride(){RuntimeRules.environment(emptyList(),mapOf("PROOT_LOADER" to "/evil"))}
 @Test fun inheritsWorkdir(){assertEquals("/app",RuntimeRules.workdir("/app",""));assertEquals("/",RuntimeRules.workdir("",""))}
 @Test(expected=IllegalArgumentException::class) fun rejectsRelativeWorkdir(){RuntimeRules.workdir("/","relative")}
}
