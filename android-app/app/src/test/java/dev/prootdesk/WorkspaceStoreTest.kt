package dev.prootdesk

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceStoreTest {
 @get:Rule val temp = TemporaryFolder()
 @Test fun relativeFileSourceMapsWithoutLongHostPath() {
  val store=WorkspaceStore(temp.newFolder()){error("unused")}
  val file=store.createEmpty("app/data/123.json",MountKind.FILE);file.writeText("value")
  assertEquals(file,store.existing("app/data/123.json",MountKind.FILE));assertEquals("value",file.readText())
  assertFalse(file.isDirectory)
 }
 @Test fun sourceTraversalAndAbsolutePathsAreRejected() {
  val store=WorkspaceStore(temp.newFolder()){error("unused")}
  listOf("../outside","a/../../outside","/data/user/0/other","a\\b").forEach { assertTrue(runCatching{store.path(it)}.isFailure) }
 }
 @Test fun symlinkParentOrLeafCannotEscapeRoot() {
  val store=WorkspaceStore(temp.newFolder()){error("unused")};val outside=temp.newFolder()
  Files.createSymbolicLink(File(store.root,"alias").toPath(),outside.toPath())
  assertTrue(runCatching{store.path("alias/config.json")}.isFailure)
  assertTrue(runCatching{store.path("alias")}.isFailure)
 }
 @Test fun missingExistingSourceDoesNotSubstituteEmptyFile() {
  val store=WorkspaceStore(temp.newFolder()){error("unused")}
  assertTrue(runCatching{store.existing("missing",MountKind.FILE)}.isFailure)
  assertFalse(File(store.root,"missing").exists())
 }
 @Test fun deletedFileMappingRequiresRestoringTheExpectedType() {
  val store = WorkspaceStore(temp.newFolder()) { error("unused") }
  val file = store.createEmpty("shared/item", MountKind.FILE)
  assertTrue(file.delete())
  fun resolve() = store.existing("shared/item", MountKind.FILE)
  assertTrue(runCatching { resolve() }.exceptionOrNull() is MappingSourceUnavailable)
  assertTrue(file.mkdir())
  assertTrue(runCatching { resolve() }.exceptionOrNull() is MappingSourceUnavailable)
  assertTrue(file.delete())
  file.writeText("restored")
  assertEquals("restored", resolve().readText())
 }
 @Test fun emptyFileInitializationPreservesKind() = runBlocking {
  val store=WorkspaceStore(temp.newFolder()){error("must not copy")}
  val (mount,created)=store.prepare(MountRequest("/app/data/123.json",copyInitial=false,sourceKind=MountSource.WORKSPACE,sourcePath="123.json",kind=MountKind.FILE),temp.newFolder())
  assertTrue(created);assertEquals(MountKind.FILE,mount.kind);assertEquals(0L,store.existing("123.json",MountKind.FILE).length())
  assertEquals(mount,VolumeMount.from(mount.json()))
 }
 @Test fun copyInitializationPassesExplicitFileKindAndCanonicalPaths() = runBlocking {
  val home=temp.newFolder();val objectDir=temp.newFolder();var args=listOf<String>()
  val store=WorkspaceStore(home){a->args=a;File(a[3]).writeText("initial")}
  val (mount,created)=store.prepare(MountRequest("/etc/config",sourceKind=MountSource.WORKSPACE,sourcePath="config",kind=MountKind.FILE),objectDir)
  assertTrue(created);assertEquals(listOf("mount-init",objectDir.canonicalPath,"/etc/config",File(store.root,"config").canonicalPath,"file"),args)
  assertEquals("initial",store.existing(mount.sourcePath,mount.kind).readText())
 }
 @Test fun wrongSourceKindIsRejectedWithoutOverwrite() = runBlocking {
  val store=WorkspaceStore(temp.newFolder()){error("no copy")};store.createEmpty("config",MountKind.DIRECTORY)
  assertTrue(runCatching{store.prepare(MountRequest("/etc/config",sourceKind=MountSource.WORKSPACE,sourcePath="config",kind=MountKind.FILE),temp.newFolder())}.isFailure)
  assertTrue(File(store.root,"config").isDirectory)
 }
 @Test fun volumePrepareRollbackOnlyRemovesNewWorkspaceSources() = runBlocking {
  val store=VolumeStore(temp.newFolder()){error("unused")};store.workspace.createEmpty("keep.json",MountKind.FILE).writeText("keep")
  val requests=listOf(MountRequest("/etc/new",copyInitial=false,sourceKind=MountSource.WORKSPACE,sourcePath="new.json",kind=MountKind.FILE),MountRequest("/data",sourceId="missing"))
  assertTrue(runCatching{store.prepare(requests,temp.newFolder(),"owner")}.isFailure)
  assertFalse(File(store.workspace.root,"new.json").exists());assertEquals("keep",File(store.workspace.root,"keep.json").readText())
 }
 @Test fun workspaceMountAndLegacyMountParseRemainSeparate() {
  val store=VolumeStore(temp.newFolder()){error("unused")}
  val legacy=store.readMounts(JSONObject(),"old").single();assertEquals(MountSource.VOLUME,legacy.sourceKind);assertEquals("old",legacy.sourceId)
  val workspace=VolumeMount("","/etc/config",MountSource.WORKSPACE,"config.json",MountKind.FILE)
  assertEquals(listOf(workspace),store.readMounts(JSONObject().put("mounts",JSONArray().put(workspace.json())),"old"))
  assertTrue(runCatching{store.readMounts(JSONObject().put("mounts",JSONArray().put(JSONObject().put("target","/data"))),"old")}.isFailure)
 }
 @Test fun networkSettingsDefaultToIpv4AndPreserveMirrors() {
  val home=temp.newFolder();val settings=DownloadSettings(home);assertEquals(IpFamilies(true,false),settings.ipFamilies.value)
  settings.setMirrors(listOf("mirror.example"));settings.setIpFamilies(false,true)
  settings.setMirrors(listOf("other.example"));val restored=DownloadSettings(home)
  assertEquals(IpFamilies(false,true),restored.ipFamilies.value);assertEquals(listOf("other.example"),restored.mirrors.value)
  assertTrue(runCatching{settings.setIpFamilies(false,false)}.isFailure)
 }
}
