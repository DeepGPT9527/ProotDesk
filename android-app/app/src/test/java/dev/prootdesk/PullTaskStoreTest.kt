package dev.prootdesk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
class PullTaskStoreTest {
 @get:Rule val temp = TemporaryFolder()
 @Test fun snapshotAndDigestPersistForInterruptedRetry() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("task-1","alpine:latest")
  val hash="sha256:"+"a".repeat(64)
  s.event("task-1",JSONObject().put("stage","download").put("message","downloading").put("imageDigest",hash).put("layers",JSONArray().put(JSONObject().put("digest","sha256:"+"b".repeat(64)).put("size",100).put("downloaded",37).put("state","downloading"))))
  val restored=PullTaskStore(home).get("task-1")
  assertEquals(PullState.INTERRUPTED,restored.state);assertEquals(hash,restored.imageDigest);assertEquals(37L,restored.downloadedBytes)
 }
 @Test fun failedTaskCanRestartAndFinishWithoutChangingId() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("task-1","repo:tag");s.finish("task-1",false,"network failed")
  s.begin("task-1");assertEquals(PullState.RUNNING,s.get("task-1").state);s.finish("task-1",true,"ready")
  assertEquals(PullState.DONE,PullTaskStore(home).get("task-1").state);assertEquals(1,s.tasks.value.size)
 }
 @Test fun unknownSizeDoesNotInventPercentageOrTotal() {
  val s=PullTaskStore(temp.newFolder());s.create("task-1","repo:tag")
  s.event("task-1",JSONObject().put("layers",JSONArray().put(JSONObject().put("digest","sha256:x").put("size",0).put("downloaded",31).put("state","downloading"))))
  assertEquals(0L,s.get("task-1").totalBytes);assertEquals(31L,s.get("task-1").downloadedBytes)
 }
 @Test fun failedByteCountRemainsRealAndMalformedPinsAreNotUsed() {
  val s=PullTaskStore(temp.newFolder());s.create("task-1","repo:tag")
  s.event("task-1",JSONObject().put("imageDigest","../../bad").put("layers",JSONArray().put(JSONObject().put("digest","layer").put("size",10).put("downloaded",99).put("state","failed"))))
  assertNull(s.get("task-1").imageDigest);assertEquals(99L,s.get("task-1").downloadedBytes)
 }
 @Test fun duplicateTaskAndUnsafeIdsDoNotOverwriteFiles() {
  val s=PullTaskStore(temp.newFolder());s.create("task-1","repo:tag")
  assertTrue(runCatching{s.create("task-1","other")}.isFailure)
  assertTrue(runCatching{s.create("../outside","other")}.isFailure)
  assertEquals("repo:tag",s.get("task-1").reference)
 }
 @Test fun progressAndResumeKeepCreationOrderAcrossReload() {
  val home=temp.newFolder();val s=PullTaskStore(home)
  s.create("old","repo:old");s.create("new","repo:new")
  val created=s.get("old").createdAt
  repeat(8){s.event("old",JSONObject().put("stage","download-$it").put("message","progress"))}
  assertEquals(listOf("new","old"),s.tasks.value.map{it.id})
  s.paused("old");s.begin("old");s.finish("old",false,"retry failed")
  assertEquals(created,s.get("old").createdAt)
  assertEquals(listOf("new","old"),PullTaskStore(home).tasks.value.map{it.id})
 }
 @Test fun pausedTaskRetainsLayersPinAndStateAfterReload() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("paused","repo:tag")
  val hash="sha256:"+"a".repeat(64)
  s.event("paused",JSONObject().put("imageDigest",hash).put("layers",JSONArray().put(JSONObject().put("digest","layer").put("size",20).put("downloaded",7))))
  s.paused("paused");s.event("paused",JSONObject().put("stage","late"));s.finish("paused",true,"late done")
  val restored=PullTaskStore(home).get("paused")
  assertEquals(PullState.PAUSED,restored.state);assertEquals(hash,restored.imageDigest);assertEquals(7L,restored.downloadedBytes)
  assertNotEquals("late",restored.stage);s.begin("paused");assertEquals(PullState.RUNNING,s.get("paused").state)
 }
 @Test fun removedRowsCannotBeRevivedByLateEventsOrCompletion() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("gone","repo:tag");s.remove("gone")
  repeat(5){s.event("gone",JSONObject().put("stage","late"));s.finish("gone",true,"late");s.paused("gone")}
  assertTrue(s.tasks.value.isEmpty());assertTrue(PullTaskStore(home).tasks.value.isEmpty())
  assertFalse(java.io.File(home,"pull-tasks/gone.json").exists());assertNull(s.getOrNull("gone"))
 }
 @Test fun legacySnapshotsWithoutCreatedAtLoadAndKeepTheirStableFallback() {
  val home=temp.newFolder();val root=java.io.File(home,"pull-tasks").apply{mkdirs()}
  java.io.File(root,"legacy.json").writeText(JSONObject().put("id","legacy").put("reference","repo:tag").put("state","RUNNING").put("updatedAt",123L).toString())
  val s=PullTaskStore(home);assertEquals(123L,s.get("legacy").createdAt);assertEquals(PullState.INTERRUPTED,s.get("legacy").state)
  s.begin("legacy");s.paused("legacy")
  assertEquals(123L,PullTaskStore(home).get("legacy").createdAt);assertEquals(PullState.PAUSED,PullTaskStore(home).get("legacy").state)
 }
 @Test fun invalidReferenceFailureKeepsCauseAndStageAcrossReload() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("invalid","invalid ref ! fixture")
  val cause="could not parse reference: invalid ref ! fixture"
  s.event("invalid",JSONObject().put("stage","error").put("message",cause))
  s.finish("invalid",false,"Image operation failed: error: $cause")
  val failed=s.get("invalid")
  assertEquals(PullState.FAILED,failed.state);assertEquals("error",failed.stage)
  assertTrue(failed.message.contains("镜像引用格式无效"));assertTrue(failed.message.contains(cause))
  assertFalse(failed.message.contains("Image operation failed"))
  assertEquals(failed,PullTaskStore(home).get("invalid"))
 }
 @Test fun progressFailureAndJsonRedactQuotedCredentialsBeforePublication() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("safe","fixture:tag")
  val raw="denied https://fixture-user:fixture-pass@example.invalid/v2 --token \"cli token secret\" password='quoted password secret' Authorization: Bearer bearer-fixture --authorization 'Basic auth-fixture' Authorization=Basic basic-fixture"
  val secrets=listOf("fixture-user","fixture-pass","cli token secret","quoted password secret","bearer-fixture","auth-fixture","basic-fixture")
  fun assertSafe(text:String) { secrets.forEach { assertFalse(it,text.contains(it)) };assertTrue(text.contains("denied"));assertTrue(text.length<=2048) }
  s.event("safe",JSONObject().put("stage","download").put("message",raw))
  assertSafe(s.get("safe").message)
  assertSafe(JSONObject(java.io.File(home,"pull-tasks/safe.json").readText()).getString("message"))
  s.finish("safe",false,raw)
  assertSafe(s.get("safe").message);assertSafe(PullTaskStore(home).get("safe").message)
  assertSafe(PullTask("json","fixture:tag",PullState.FAILED,"error",raw).json().getString("message"))
 }
 @Test fun legacyFailureMessagesAreRedactedOnLoadWithoutChangingTaskIdentity() {
  val home=temp.newFolder();val root=java.io.File(home,"pull-tasks").apply{mkdirs()}
  java.io.File(root,"legacy.json").writeText(JSONObject().put("id","legacy").put("reference","fixture:tag")
   .put("state","FAILED").put("stage","download").put("message","denied --token 'legacy token secret'").put("updatedAt",123L).toString())
  val restored=PullTaskStore(home).get("legacy")
  assertEquals("legacy",restored.id);assertEquals(PullState.FAILED,restored.state);assertEquals("download",restored.stage)
  assertEquals(123L,restored.updatedAt);assertTrue(restored.message.contains("denied"));assertFalse(restored.message.contains("legacy token secret"))
 }
 @Test fun missingFailureReasonIsExplicitAndLongMessagesRemainBounded() {
  val s=PullTaskStore(temp.newFolder());s.create("empty","fixture:tag")
  s.finish("empty",false,"Image operation failed. See task log.")
  assertTrue(s.get("empty").message.contains("核心未返回具体原因"))
  assertTrue(s.get("empty").message.contains("resolve"))
  s.create("long","fixture:other");s.finish("long",false,"failed\n"+"x".repeat(4096))
  assertTrue(s.get("long").message.length<=2048);assertFalse(s.get("long").message.contains('\n'))
  s.create("volatile","fixture:other");s.failedInMemory("volatile","--token 'volatile secret'")
  assertTrue(s.get("volatile").message.contains("仅本次会话"));assertFalse(s.get("volatile").message.contains("volatile secret"))
 }
 @Test fun removalOnlyDeletesTaskRecordsNotImagesOrCache() {
  val home=temp.newFolder();val s=PullTaskStore(home);s.create("task","repo:tag")
  val image=java.io.File(home,"images/task/keep").apply{parentFile!!.mkdirs();writeText("committed image")}
  val cache=java.io.File(home,"download-cache/parts/blob.part").apply{parentFile!!.mkdirs();writeText("partial")}
  s.remove("task");assertEquals("committed image",image.readText());assertEquals("partial",cache.readText())
  assertTrue(runCatching{s.remove("../outside")}.isFailure)
 }
}
