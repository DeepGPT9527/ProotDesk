package dev.prootdesk

/** Docker's exec-form semantics: overriding Cmd does not discard Entrypoint. */
object RuntimeRules {
 fun command(entrypoint:List<String>,imageCmd:List<String>,overrideCmd:List<String>?):List<String> {
  val result=entrypoint+(overrideCmd?:imageCmd)
  require(result.isNotEmpty()&&result.all{!it.contains('\u0000')}) { "Image has no valid command" }
  return result
 }
 fun environment(imageEnv:List<String>,overrideEnv:Map<String,String>):Map<String,String> {
  val env=linkedMapOf<String,String>()
  imageEnv.forEach { if(it.contains('=')) env[it.substringBefore('=')]=it.substringAfter('=') }
  overrideEnv.forEach { (key,value)->
   require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))&&!value.contains('\u0000')) { "Invalid environment variable" }
   require(!key.startsWith("PROOT_")&&key!="PROOTDESK_DNS"&&key!="LD_LIBRARY_PATH") { "Runtime-reserved environment variable" }
   env[key]=value
  }
  // Runtime control variables from an OCI image must never alter the host proot launcher.
  env.keys.toList().filter { it.startsWith("PROOT_")||it=="PROOTDESK_DNS"||it=="LD_LIBRARY_PATH" }.forEach { env.remove(it) }
  if(env["PATH"].isNullOrBlank())env["PATH"]="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
  env["TERM"]="xterm-256color";env["HOME"]=env["HOME"]?:"/root"
  return env
 }
 fun workdir(image:String,override:String):String {
  val value=override.ifBlank{image.ifBlank{"/"}}
  require(value.startsWith('/')&&!value.contains('\u0000')) { "Working directory must be absolute" }
  return value
 }
}
