package io.dsh.localkb

import java.math.BigDecimal
import java.math.MathContext

object ColumnStats {
    private fun cells(s:String,separator:Char):List<String> {
        val row=mutableListOf<String>()
        val cell=StringBuilder()
        var quoted=false
        var i=0
        while(i<s.length) {
            val c=s[i++]
            if(c=='"') {
                if(quoted && s.getOrNull(i)=='"') { cell.append('"');i++ }
                else quoted=!quoted
            } else if(!quoted && c==separator) {row.add(cell.toString());cell.clear()}
            else cell.append(c)
        }
        require(!quoted) {"引号不完整，无法确定列"}
        return row+cell.toString()
    }

    fun compute(db:Db,d:DocItem,col:String,filter:String,sheet:String):String {
        val xlsx=d.kind=="xlsx"
        val key=col.trim().uppercase()
        require(if(xlsx) key.matches(Regex("[A-Z]{1,3}")) && sheet.isNotBlank() else (key.toIntOrNull() ?: 0)>0) {
            if(xlsx) "请填写工作表名称和列字母，例如 B" else "请输入从 1 开始的列序号"
        }
        var n=0
        var total=BigDecimal.ZERO
        var title=""
        var header=false
        val examples=mutableListOf<String>()
        val sep=if(d.name.endsWith(".tsv",true)) '\t' else ','
        fun add(value:String,id:String) {
            val number=requireNotNull(value.trim().toBigDecimalOrNull()) { "$id 不是普通数值，已停止。请检查空值、公式、单位和日期。" }
            require(number.scale() in -100..100 && number.precision()<=100) { "数值超出可计算范围" }
            n++;total+=number
            if(examples.size<12) examples.add(id)
        }
        db.readableDatabase.rawQuery("SELECT body FROM source_unit WHERE doc_id=? ORDER BY page",arrayOf(d.id.toString())).use { c ->
            while(c.moveToNext()) {
                val block=c.getString(0)
                if(xlsx) {
                    if(block.substringBefore('\n')!="【工作表：$sheet】") continue
                    for(row in block.lines().drop(2).filter { it.isNotBlank() }) {
                        val cell=row.split('\t').firstOrNull { it.matches(Regex("$key\\d+=.*")) }
                        if(!header) {
                            title=requireNotNull(cell) { "表头缺列" }.substringAfter('=')
                            header=true
                            continue
                        }
                        if(filter.isNotEmpty() && row.split('\t').none {
                            '=' in it && it.substringAfter('=').contains(filter,true)
                        }) continue
                        val selected=requireNotNull(cell) { "存在缺列记录，停止合计" }
                        add(selected.substringAfter('='),selected.substringBefore('='))
                    }
                } else {
                    val i=key.toInt()-1
                    val lines=block.split(Regex("""\n(?=行\d+\t)"""))
                    title=requireNotNull(cells(lines.first().removePrefix("【表格】"),sep).getOrNull(i)) { "表头缺列" }
                    for(row in lines.drop(1)) {
                        val data=cells(row.substringAfter('\t'),sep)
                        if(data.none { it.contains(filter,true) }) continue
                        val v=requireNotNull(data.getOrNull(i)) { "存在缺列记录，停止合计" }
                        add(v,row.substringBefore('\t'))
                    }
                }
            }
        }
        require(n>0) { "没有可计算的记录，请检查工作表和筛选词" }
        val avg=total.divide(BigDecimal(n),MathContext.DECIMAL64).stripTrailingZeros()
        return "$title · $n 行\n合计 ${total.toPlainString()} · 平均 ${avg.toPlainString()}\n核对位置 "+examples.joinToString()
    }
}
