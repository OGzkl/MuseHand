package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PlanCompatibility
import kotlinx.serialization.json.*

internal object PlanAudit {
    fun record(raw:String,d:InputDiagnostics?,error:String?=null) {
        if(d==null) return
        val parsed=if(raw.length<=32768) runCatching { Json.parseToJsonElement(raw) }.getOrNull() else null
        val array=(if(parsed is JsonObject) parsed["steps"] else parsed) as? JsonArray
        array?.drop(if(parsed is JsonArray && (array.firstOrNull() as? JsonObject)?.keys==setOf("mode")) 1 else 0)?.take(16)?.forEachIndexed { i,entry ->
            val obj=entry as? JsonObject ?: return@forEachIndexed
            d.mark("requested_action_$i",PlanCompatibility.action(obj))
            if(runCatching { PlanCompatibility.normalize(obj,i)!=obj }.getOrDefault(false)) d.mark("plan_normalized",true)
        }
        if(error==null) return
        Regex("""(?:step|line) (\d+)""").find(error)?.groupValues?.get(1)?.let { d.mark("invalid_step",it) }
        val reason=error.replaceFirst(Regex("""^(?:step|line) \d+: """),"").lowercase()
        val code=listOf("missing","unknown","conflicting","unsupported","invalid","empty","too many","expected","must be")
            .firstOrNull { reason.startsWith(it) } ?: "constraint"
        d.mark("invalid_reason",code.replace(' ','_'))
        val arg=reason.substringBefore(':').substringAfter(' ')
        if(arg in setOf("label","text","target","action","direction","seconds","wait seconds","key","fill text","type text","scroll direction","plan key","page","control","goal","labels","steps array"))
            d.mark("invalid_field",arg.replace(' ','_'))
    }
}
