package io.dsh.localkb

import org.json.JSONObject

/** A vocabulary belongs to a single library. A query is expanded locally for lookup
 * only. Never rewrite the question, the selected passage or the stored embedding. */
internal object Synonyms {
    data class Vocabulary(val enabled:Boolean = true, val custom:String = "")
    data class Expansion(val subject:String, val alternatives:List<String>, val qualifiers:List<String>,
                         val hours:Boolean=false) {
        fun contains(body:String,word:String)=if(hours) timeLocation(body,word)>=0 else find(body,word)>=0
        fun qualifies(body:String) = qualifiers.isEmpty() || qualifiers.any { it in body } ||
            ("价格" in qualifiers && price.containsMatchIn(body))
        fun match(body:String):String? {
            if (!qualifies(body)) return null
            return alternatives.firstOrNull { contains(body,it) }
        }
    }

    private val hourQuestion=Regex("""^(?:本店|门店|店铺|商店|这家店|你们)?(?:几点|何时|几时|什么时候|什么时间)(打烊|闭店|关门|开门|开始营业)$""")
    private val opening=listOf("开门","开始营业")
    private val closing=listOf("打烊","闭店","关门")
    private val schedules=listOf("营业时间","营业时段")
    private const val TIME="""(?:(?:[01]?\d|2[0-4]):[0-5]\d|(?:[01]?\d|2[0-4]|[一二三四五六七八九十两]{1,3})[时点](?:半|[0-5]?\d分?)?)"""
    private val clock=Regex(TIME)
    private val interval=Regex("""$TIME\s*(?:至|到|[-~—–])\s*(?:次日|翌日)?(?:凌晨|上午|中午|下午|晚上|早上|晚|早)?\s*$TIME""")
    private fun hourWord(q:String)=hourQuestion.matchEntire(q)?.groupValues?.get(1)

    // "营业时间" alone says nothing about closing. With a time question,
    // require a full interval for a schedule, or an explicit time for a verb.
    private fun timeLocation(body:String,word:String):Int {
        var at=body.indexOf(word)
        while(at>=0) {
            val start=maxOf(at-28,body.lastIndexOfAny(charArrayOf('。','；',';','\n'),at)+1)
            val end=body.indexOfAny(charArrayOf('。','；',';','\n'),at).takeIf { it>=0 } ?: body.length
            val nearby=body.substring(start,minOf(end,at+60))
            if((if(word in schedules) interval else clock).containsMatchIn(nearby)) return at
            at=body.indexOf(word,at+word.length)
        }
        return -1
    }

    fun scheduleEvidence(query:String,word:String) = word in schedules &&
        hourWord(clean(Hybrid.norm(query.substringBefore(' '))))!=null

    private fun Char?.isCode() = this!=null && (this in 'a'..'z' || this in '0'..'9' || this=='_')

    /** Both arguments are normalized. Latin abbreviations must stand on their own. */
    fun find(body:String,word:String):Int {
        var at=body.indexOf(word)
        if(word.first().code>127) return at
        while(at>=0) {
            if(!body.getOrNull(at-1).isCode() && !body.getOrNull(at+word.length).isCode()) return at
            at=body.indexOf(word,at+1)
        }
        return -1
    }

    /** Preserve original coordinates, including leading whitespace and full-width Latin. */
    fun focus(text:String,word:String,query:String):IntRange? {
        val normalized=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC).lowercase()
        val at=if(scheduleEvidence(query,word)) timeLocation(normalized,word) else find(normalized,word)
        if(at<0) return null
        if(normalized.length==text.length) return at until at+word.length
        // Compatibility ligatures can expand to multiple letters. Resolve both
        // boundaries only on the uncommon path where coordinates differ.
        fun offset(end:Int):Int {
            var i=0
            var pos=0
            while(i<text.length && pos<end) {
                val next=i+Character.charCount(text.codePointAt(i))
                pos+=java.text.Normalizer.normalize(text.substring(i,next),java.text.Normalizer.Form.NFKC).lowercase().length
                i=next
            }
            return i
        }
        val range=offset(at) until offset(at+word.length)
        return range.takeIf { !it.isEmpty() && word in Hybrid.norm(text.substring(it)) }
    }

    private val price=Regex("""(?:\d\s*(?:元|块钱|人民币)|[¥￥]\s*\d)""")
    private val groupSep=Regex("[=＝,，]")
    private val valid=Regex("""(?:[\p{IsHan}]{2,16}|[a-z]{2,24})""")
    private val head=Regex("^(?:请问|请帮我查一下|帮我查一下|查一下|查找|搜索|关于|什么是|找一下|查询|介绍一下|请介绍|请查找|请搜索)\\s*")
    private val ending=Regex("(?:是什么|有哪些|是多少|怎么样|有哪些资料|的资料|的介绍|指什么|怎么说|呢|吗|吧)$")
    private val questionPrefix=Regex("^(?:如何|怎么|怎样|是否|能否|可以)")
    private val intent=Regex("^(?:的|如何|怎么|怎样|是否|能否|可以|多少钱|价格|价钱|售价|用途|保修|质保|维护|保存|储存|费用|使用|故障|售后|时间|说明|操作|标准|安装|申请|要求|流程|期限)")
    // Deliberately exclude related but non-equivalent terms such as 退货/退款 and 订金/定金.
    val builtIn:Map<String,List<String>> by lazy {
        parse("""
            西红柿=番茄
            土豆=马铃薯=洋芋
            红薯=甘薯
            玉米=玉蜀黍
            菠萝=凤梨
            洋葱=圆葱
            花生=落花生
            草莓=士多啤梨
            黄瓜=青瓜
            猕猴桃=奇异果
            香菜=芫荽
            西兰花=青花菜
            维生素=维他命
            自行车=脚踏车=单车
            公交车=公共汽车=巴士
            出租车=出租汽车=的士
            飞机票=机票
            身份证=居民身份证
            邮编=邮政编码
            邮箱地址=电子邮件地址
            简历=个人履历
            加班费=加班工资
            年休假=年假
            差旅费=差旅费用
            报销单=费用报销单
            售后服务=售后
            质保期=保修期
            截止日期=截止日
            营业时间=营业时段
            打烊时间=闭店时间=关门时间
            联系电话=联系电话号码
            保质期=保质期限
            快递单号=运单号
            订货单=订购单
            照片=相片
            电影=影片
            电脑=计算机=computer
            台式机=台式电脑
            笔记本电脑=笔电
            手机=移动电话
            智能手机=智能型手机
            操作系统=os
            中央处理器=cpu
            显卡=显示卡
            固态硬盘=ssd
            机械硬盘=hdd
            主板=主机板
            内存条=内存模块
            鼠标=滑鼠
            打印机=印表机
            充电宝=移动电源
            蓝牙=bluetooth
            互联网=因特网=internet
            无线局域网=wlan
            局域网=lan
            广域网=wan
            服务器=伺服器
            客户端=用户端
            软件=软体
            硬件=硬体
            数据库=资料库=database
            表格软件=电子表格软件
            程序员=程序设计员
            源代码=源码
            编程语言=程序设计语言
            应用程序接口=应用编程接口=api
            图形用户界面=gui
            命令行界面=cli
            操作手册=使用手册
            用户名=用户名称
            搜索引擎=搜寻引擎
            二维码=二维条码
            人工智能=ai
            大语言模型=大型语言模型=llm
            自然语言处理=nlp
            光学字符识别=ocr
            语音识别=自动语音识别=asr
            语音合成=文本转语音=tts
            检索增强生成=rag
            向量嵌入=embedding
            虚拟现实=vr
            增强现实=ar
            天气预报=气象预报=气象预告
        """.trimIndent())
    }

    fun key(kb:Long)="kb_synonyms_$kb"

    fun parse(text:String):Map<String,List<String>> {
        require(text.length<=8192) { "同义词设置不能超过 8192 个字符" }
        val result=mutableMapOf<String,List<String>>()
        var count=0
        text.lineSequence().forEachIndexed { index,line ->
            if(line.isBlank()) return@forEachIndexed
            require(++count<=128) { "每个知识库最多设置 128 组同义词" }
            val words=line.split(groupSep).map(Hybrid::norm)
            require(words.size in 2..6 && words.all(valid::matches)) {
                "第 ${index+1} 行需要 2 至 6 个词，每个词限 2 至 16 个汉字或 2 至 24 个英文字母"
            }
            require(words.all { Hybrid.tokenize(it).isNotEmpty() }) { "第 ${index+1} 行含有无法单独检索的常用问句词" }
            require(words.distinct().size==words.size && words.none(result::containsKey)) {
                "第 ${index+1} 行有重复词，同一个词只能属于一组"
            }
            // Prefer the most specific literal when two aliases overlap in the same excerpt.
            val longestFirst=words.sortedByDescending { it.length }
            words.forEach { result[it]=longestFirst.filterNot { other -> other==it } }
        }
        return result
    }

    fun load(db:Db,kb:Long):Vocabulary {
        val raw=db.getSetting(key(kb)) ?: return Vocabulary()
        return runCatching {
            val json=JSONObject(raw)
            Vocabulary(json.optBoolean("enabled",true),json.optString("custom"))
        }.getOrDefault(Vocabulary(false))
    }

    fun save(db:Db,kb:Long,value:Vocabulary) {
        parse(value.custom)
        db.transaction { sql ->
            check(sql.rawQuery("SELECT 1 FROM kb WHERE id=?",arrayOf(kb.toString())).use { it.moveToFirst() }) { "知识库已删除" }
            val encoded=JSONObject().put("enabled",value.enabled).put("custom",value.custom.trim()).toString()
            sql.execSQL("INSERT OR REPLACE INTO setting(k,v) VALUES(?,?)",arrayOf(key(kb),encoded))
        }
    }

    private fun clean(q:String)=q.trimEnd('？','?','。','！','!').replaceFirst(head,"").replace(ending,"").trim()

    fun plan(value:Vocabulary,question:String):Expansion? {
        val q=Hybrid.norm(question)
        if(q.length !in 2..40 || q.any { it.isDigit() || it in "“”‘’\"'《》/_.-「」" }) return null
        val custom=if(value.custom.isBlank()) emptyMap() else runCatching { parse(value.custom) }.getOrNull() ?: return null
        // A word may itself start with a request verb ("搜索引擎") or finish
        // with a question particle. Try the intact term before peeling wrappers.
        var phrase=q.trimEnd('？','?','。','！','!').trimEnd()
        while(phrase.length>=2) {
            expand(phrase,value.enabled,custom)?.let { return it }
            val shorter=phrase.replace(ending,"").trimEnd()
            if(shorter!=phrase) expand(shorter,value.enabled,custom)?.let { return it }
            val next=phrase.replaceFirst(head,"")
            if(next==phrase) break
            phrase=next
        }
        return null
    }

    private fun expand(subject:String,enabled:Boolean,custom:Map<String,List<String>>):Expansion? {
        val action=hourWord(subject)
        if(enabled && action!=null) {
            val terms=if(action in opening) opening else closing
            if(terms.none(custom::containsKey)) {
                val alternatives=(terms-action)+schedules.filterNot(custom::containsKey)
                return Expansion(action,alternatives,emptyList(),hours=true)
            }
        }
        // Longest subject first. A user-defined group shadows overlapping built-in groups.
        for(end in minOf(subject.length,24) downTo 2) {
            val word=subject.take(end)
            val terms=custom[word] ?: if(enabled) builtIn[word]?.takeUnless { it.any(custom::containsKey) } else null
            if(terms==null) continue
            val rest=subject.drop(end).trim()
            if(rest.isNotEmpty() && !intent.containsMatchIn(rest)) continue
            val qualifier=rest.removePrefix("的").replace(questionPrefix,"").replace(ending,"").trimEnd()
            val qualifiers=when(qualifier) {
                "价格","多少钱","售价","价钱" -> listOf("价格","售价","价钱")
                "保修","质保" -> listOf("保修","质保")
                else -> Hybrid.tokenize(qualifier).distinct()
            }
            if(rest.isNotEmpty() && qualifiers.isEmpty()) return null
            return Expansion(word,terms,qualifiers)
        }
        return null
    }
}
