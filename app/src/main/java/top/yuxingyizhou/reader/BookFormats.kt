package top.yuxingyizhou.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.io.*
import java.nio.charset.Charset

internal val String.bookExt get() = substringAfterLast('.', "").lowercase().takeIf { it=="pdf" || it=="mobi" } ?: "epub"

internal fun File.pdf(): PdfRenderer {
    val fd = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)
    return try { PdfRenderer(fd) } catch(e: Exception) { fd.close(); throw IOException("无法打开 PDF，请检查文件是否损坏或加密",e) }
}
internal fun PdfRenderer.renderPage(index:Int,width:Int):Bitmap = openPage(index).use { page ->
    val scale = minOf(width.coerceIn(1,3000).toDouble()/page.width, 4400.0/page.height,
        kotlin.math.sqrt(6000000.0/page.width/page.height))
    Bitmap.createBitmap((page.width*scale).toInt().coerceAtLeast(1),(page.height*scale).toInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888).also {
        it.eraseColor(Color.WHITE)
        page.render(it,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    }
}

internal data class MobiPart(val text:String="",val image:Int=-1)
internal data class MobiBook(val title:String,val author:String,val isbn:String,val parts:List<MobiPart>,
                            val boundaries:IntArray,val cover:Int) {
    fun bitmap(file:File,index:Int,width:Int):Bitmap? {
        if(index !in 1 until boundaries.lastIndex) return null
        val bytes=RandomAccessFile(file,"r").use {
            it.seek(boundaries[index].toLong())
            ByteArray(boundaries[index+1]-boundaries[index]).also(it::readFully)
        }
        val options=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
        if(options.outWidth<=0 || options.outHeight<=0)return null
        options.inJustDecodeBounds=false
        while(options.outWidth/options.inSampleSize.coerceAtLeast(1)>width*2 ||
            options.outHeight/options.inSampleSize.coerceAtLeast(1)>3500) options.inSampleSize=options.inSampleSize.coerceAtLeast(1)*2
        return BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
    }
}

// PalmDOC record decompression. A back reference cannot cross a record boundary.
internal fun palmText(bytes:ByteArray, end:Int=bytes.size):ByteArray {
    val out=ByteArray(65536)
    var pos=0
    var n=0
    fun next():Int {require(pos<end);return bytes[pos++].toInt() and 255}
    fun emit(b:Int){ require(n<out.size);out[n++]=b.toByte() }
    while(pos<end) {
        val b=next()
        when(b) {
            in 1..8 -> repeat(b){emit(next())}
            in 128..191 -> {
                val pair=((b and 63) shl 8) or next()
                val distance=pair shr 3
                require(distance in 1..n)
                repeat(3+(pair and 7)){emit(out[n-distance].toInt())}
            }
            in 192..255 -> {emit(32);emit(b xor 128)}
            else -> emit(b)
        }
    }
    return out.copyOf(n)
}

internal fun readMobi(file:File):MobiBook = RandomAccessFile(file,"r").use { f ->
    fun at(i:Int)=f.seek(i.toLong())
    fun u16(i:Int):Int {at(i);return f.readUnsignedShort()}
    fun int(i:Int):Int {at(i);return f.readInt()}
    fun bytes(start:Int,len:Int):ByteArray {require(len in 0..(12*1024*1024));at(start);return ByteArray(len).also(f::readFully)}
    require(String(bytes(60,8))=="BOOKMOBI"){"无效的 MOBI 文件"}
    val count=u16(76)
    val offsets=IntArray(count+1){if(it==count)f.length().toInt() else int(78+8*it)}
    require(count>=2 && offsets.first()>=78+8*count && (1..count).all{offsets[it]>=offsets[it-1]})
    val h=offsets[0]
    require(offsets[1]-h>=116 && String(bytes(h+16,4))=="MOBI")
    val compression=u16(h)
    require(u16(h+12)==0){"暂不支持加密的 MOBI"}
    require(compression==1 || compression==2){"暂不支持此 MOBI 压缩方式"}
    val version=int(h+36)
    require(version<8){"暂不支持独立 KF8 文件"}
    val encoding=when(int(h+28)){65001->Charsets.UTF_8;936->Charset.forName("GBK");else->Charset.forName("windows-1252")}
    val firstImage=int(h+108)
    val records=u16(h+8)
    val length=int(h+4)
    require(records in 1 until count && length in 1..8388608){"MOBI 正文过大或记录无效"}
    val name=h+int(h+84)
    val size=int(h+88)
    val title=if(size in 1..4096 && name in h..(offsets[1]-size)) String(bytes(name,size),encoding) else ""
    val headerLength=int(h+20)
    require(headerLength in 100..(offsets[1]-h-16))
    val ex=h+16+headerLength
    var author=""
    var isbn=""
    var cover=-1
    if(ex+12<=offsets[1] && String(bytes(ex,4))=="EXTH"){
        var p=ex+12
        repeat(int(ex+8).coerceIn(0,4096)){
            require(p+8<=offsets[1])
            val len=int(p+4)
            require(len in 8..(offsets[1]-p))
            when(int(p)){
                100 -> if(author.isEmpty()) author=String(bytes(p+8,len-8),encoding)
                104 -> isbn=String(bytes(p+8,len-8),encoding)
                201 -> if(len>=12) cover=firstImage+int(p+8)
            }
            p+=len
        }
    }
    val flags=if(headerLength>=228 && version>=5)u16(h+242) else 0
    val html=ByteArrayOutputStream()
    for(i in 1..records){
        val raw=bytes(offsets[i],offsets[i+1]-offsets[i])
        var end=raw.size
        repeat(Integer.bitCount(flags shr 1)){
            var extra=0
            for(j in 0..3){
                val b=raw[end-1-j].toInt() and 255
                extra=extra or ((b and 127) shl (7*j))
                if(b>=128)break
            }
            require(extra in 1..end)
            end-=extra
        }
        if(flags and 1!=0)end-=(raw[end-1].toInt() and 3)+1
        if(compression==2)html.write(palmText(raw,end)) else html.write(raw,0,end)
        require(html.size()<=8454144)
    }
    require(html.size()>=length)
    val doc=Jsoup.parse(String(html.toByteArray(),0,length,encoding))
    val parts=mutableListOf<MobiPart>()
    val text=StringBuilder()
    fun flush(){
        text.toString().trim().chunked(900).forEach{parts.add(MobiPart(it))}
        text.clear()
    }
    doc.body().traverse(object:org.jsoup.select.NodeVisitor {
        override fun head(node:org.jsoup.nodes.Node,depth:Int){
            if(node is TextNode)text.append(node.text())
            if(node is Element){
                if(node.isBlock || node.tagName()=="br")flush()
                if(node.tagName()=="img"){
                    flush()
                    val id=node.attr("recindex").toIntOrNull() ?: return
                    val image=firstImage+id-1
                    if(id>0 && image in 1 until count)parts.add(MobiPart(image=image))
                }
            }
        }
        override fun tail(node:org.jsoup.nodes.Node,depth:Int){if(node is Element && node.isBlock)flush()}
    })
    flush()
    require(parts.isNotEmpty() && parts.size<=100000){"没有可读取的 MOBI 正文"}
    MobiBook(title,author,isbn,parts,offsets,if(cover in 1 until count) cover else parts.firstOrNull{it.image>0}?.image ?: -1)
}
