package dev.prootdesk
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
class AppModelsTest {
 @get:Rule val temp=TemporaryFolder()
 @Test fun readsDefaultsAndMultipleProtocols(){val d=ImageDefaults.from(JSONObject("""{"entrypoint":["/entry"],"cmd":["serve","hello world"],"env":["A=x=y"],"workingDir":"/app","exposedPorts":["80/tcp","53/udp"],"volumes":["/app/config"],"rootfsBytes":42}"""));assertEquals("x=y",d.env["A"]);assertEquals(listOf("80/tcp","53/udp"),d.ports);assertEquals(42L,d.rootfsBytes);assertEquals("hello world",d.cmd[1])}
 @Test fun legacyDefaultsRemainValid(){val d=ImageDefaults.from(JSONObject("""{"cmd":["/app"]}"""));assertTrue(d.ports.isEmpty());assertTrue(d.volumeTargets.isEmpty());assertEquals("/",d.workdir);assertNull(d.rootfsBytes)}
 @Test fun onlyDifferencesBecomeOverrides(){assertEquals(mapOf("B" to "new"),ConfigEdits.envOverrides(mapOf("A" to "same"),mapOf("A" to "same","B" to "new")));assertNull(ConfigEdits.cmdOverride(listOf("serve"),listOf("serve")));assertEquals("",ConfigEdits.workdirOverride("/app","/app"))}
 @Test fun portsNormalizeWithoutMapping(){assertEquals(listOf("80/tcp","443/tcp","53/udp"),ConfigEdits.ports("80, 443/tcp\n53/UDP 80/tcp"))}
 @Test(expected=IllegalArgumentException::class) fun rejectsInvalidPorts(){ConfigEdits.ports("65536/tcp")}
 @Test fun validatesIndependentVolumeTargets(){MountRules.validate(listOf(MountRequest("/app/config"),MountRequest("/var/lib/mysql","volume-1")));assertEquals("/app/config",MountRules.target("/app/./config/"))}
 @Test(expected=IllegalArgumentException::class) fun rejectsOverlappingMounts(){MountRules.validate(listOf(MountRequest("/app"),MountRequest("/app/data")))}
 @Test(expected=IllegalArgumentException::class) fun rejectsHostTraversal(){MountRules.target("/app/../outside")}
 @Test fun mirrorListPersistsPriority(){val home=temp.newFolder();val s=DownloadSettings(home);s.setMirrors(listOf("https://MIRROR.EXAMPLE/","second.example:443","mirror.example"));assertEquals(listOf("mirror.example","second.example:443"),DownloadSettings(home).mirrors.value)}
 @Test(expected=IllegalArgumentException::class) fun rejectsCredentialsInMirror(){DownloadSettings.normalize("https://user:secret@mirror.example")}
 @Test fun journalPersistsSourcesAndRedactsSecrets(){val home=temp.newFolder();val j=JournalStore(home);j.append(LogSource.ENGINE,"https://user:secret@host/path token=private bearer abcdef",scope="container-1");j.append(LogSource.CLIENT,"opened logs");val loaded=JournalStore(home).entries.value;assertEquals(2,loaded.size);assertEquals(LogSource.ENGINE,loaded[0].source);assertFalse(loaded[0].message.contains("private"));assertFalse(loaded[0].message.contains("secret"));assertFalse(loaded[0].message.contains("abcdef"));assertEquals("container-1",loaded[0].scope)}
}
