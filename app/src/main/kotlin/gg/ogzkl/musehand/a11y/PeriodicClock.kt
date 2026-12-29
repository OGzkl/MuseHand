package gg.ogzkl.musehand.a11y

// Only affects settling. Every event still invalidates action references and frames.
internal class PeriodicClock {
    private val pattern = Regex("""(?:([0-9]{1,2}):)?([0-5]?[0-9]):([0-5][0-9])""")
    private data class Tick(val time:Long,val value:Int,val delta:Int,val repeats:Int)
    private val ticks = linkedMapOf<String,Tick>()
    fun update(key:String, text:String, now:Long): Boolean {
        val m=pattern.matchEntire(text) ?: return false
        val v=(m.groupValues[1].toIntOrNull() ?: 0)*3600+m.groupValues[2].toInt()*60+m.groupValues[3].toInt()
        val old=ticks.remove(key)
        val delta=v-(old?.value ?: v)
        val repeats=if(old!=null && now-old.time in 750..1250 && (delta==1 || delta== -1))
            if(delta==old.delta) old.repeats+1 else 1 else 0
        if(ticks.size>=32) ticks.remove(ticks.keys.first())
        ticks[key]=Tick(now,v,delta,repeats)
        return repeats>=3 && v>1
    }
}
