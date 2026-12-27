package io.dsh.localkb

/** Only flag possible conflicts. The user can check the cited passage in the source card. */
object ClaimChecks {
    private val cite=Regex("""\[(\d+)]""")
    private val date=Regex("""\d{4}[-./年]\d{1,2}[-./月]\d{1,2}日?""")
    private val quantity=Regex("""(?<![\d.])(-?\d+(?:\.\d+)?)\s*(万元|元|美元|天|日|小时|分钟|个月|年|次|岁|公斤|千克|克|厘米|米|%|％)""")
    private val opposites=listOf("允许" to "不允许","可以" to "不可以","支持" to "不支持","可退" to "不可退","允许" to "禁止","需要" to "无需")
    private fun dates(s:String)=date.findAll(s).map { d ->
        Regex("""\d+""").findAll(d.value).map { it.value.toInt() }.toList()
    }.toSet()
    private fun numbers(s:String)=quantity.findAll(date.replace(s,"")).map {
        it.groupValues[1].toBigDecimal().stripTrailingZeros() to it.groupValues[2].replace('％','%')
    }.toSet()

    fun warnings(answer:String, included:List<Hit>):Set<String> = buildSet {
        for(sentence in answer.split(Regex("""[。！？；\n]"""))) {
            val refs=cite.findAll(sentence).mapNotNull { m ->
                m.groupValues[1].toIntOrNull()?.let { included.getOrNull(it-1)?.text }
            }.toList()
            if(refs.isEmpty()) continue
            val source=refs.joinToString("\n")
            val claim=cite.replace(sentence,"")
            if(!dates(source).containsAll(dates(claim))) add("日期请核对原文")
            if(!numbers(source).containsAll(numbers(claim))) add("数值或单位请核对原文")
            if(opposites.any { (yes,no) ->
                val positive=claim.replace(no,"").contains(yes)
                val evidence=source.replace(no,"").contains(yes)
                positive && no in source && !evidence || no in claim && evidence && no !in source
            }) add("肯定或否定表述请核对原文")
        }
    }
}
