package com.thoxy.teluma

import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.Reader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/**
 * The few XmlPullParser calls Xmltv makes, over the JDK's StAX reader: android.util.Xml is a stub in unit tests.
 * Strict XML only (no relaxed mode, no HTML entities): enough for the guides written by the tests.
 */
class StaxPull : XmlPullParser {
    private var r: XMLStreamReader? = null
    private var event = XmlPullParser.START_DOCUMENT
    private var text: String? = null

    override fun setInput(inputStream: InputStream, inputEncoding: String?) {
        val f = XMLInputFactory.newInstance()
        f.setProperty(XMLInputFactory.IS_COALESCING, true)
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false)
        f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false)
        r = f.createXMLStreamReader(inputStream)
        event = XmlPullParser.START_DOCUMENT
    }

    override fun setInput(`in`: Reader) { r = XMLInputFactory.newInstance().createXMLStreamReader(`in`) }

    override fun next(): Int {
        val x = r!!
        while (true) {
            if (!x.hasNext()) { event = XmlPullParser.END_DOCUMENT; return event }
            when (x.next()) {
                XMLStreamConstants.START_ELEMENT -> { event = XmlPullParser.START_TAG; return event }
                XMLStreamConstants.END_ELEMENT -> { event = XmlPullParser.END_TAG; return event }
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> { text = x.text; event = XmlPullParser.TEXT; return event }
                XMLStreamConstants.END_DOCUMENT -> { event = XmlPullParser.END_DOCUMENT; return event }
                else -> {}
            }
        }
    }

    override fun nextText(): String {
        if (event != XmlPullParser.START_TAG) throw IllegalStateException("not on a start tag")
        var t = next()
        val sb = StringBuilder()
        while (t == XmlPullParser.TEXT) { sb.append(text); t = next() }
        if (t != XmlPullParser.END_TAG) throw IllegalStateException("text expected")
        return sb.toString()
    }

    override fun getEventType() = event
    override fun getName(): String? = if (event == XmlPullParser.START_TAG || event == XmlPullParser.END_TAG) r!!.localName else null
    override fun getAttributeValue(namespace: String?, name: String): String? {
        val x = r!!
        for (i in 0 until x.attributeCount) if (x.getAttributeLocalName(i) == name) return x.getAttributeValue(i)
        return null
    }
    override fun getText(): String? = if (event == XmlPullParser.TEXT) text else null
    override fun setFeature(name: String?, state: Boolean) {}
    override fun getFeature(name: String?) = false
    override fun defineEntityReplacementText(entityName: String?, replacementText: String?) {}

    private fun no(): Nothing = throw UnsupportedOperationException()
    override fun setProperty(name: String?, value: Any?) {}
    override fun getProperty(name: String?): Any? = null
    override fun getInputEncoding(): String? = null
    override fun getNamespaceCount(depth: Int) = 0
    override fun getNamespacePrefix(pos: Int): String = no()
    override fun getNamespaceUri(pos: Int): String = no()
    override fun getNamespace(prefix: String?): String? = null
    override fun getDepth() = 0
    override fun getPositionDescription() = ""
    override fun getLineNumber() = -1
    override fun getColumnNumber() = -1
    override fun isWhitespace() = text?.isBlank() ?: false
    override fun getTextCharacters(holderForStartAndLength: IntArray?): CharArray = no()
    override fun getNamespace(): String = ""
    override fun getPrefix(): String? = null
    override fun isEmptyElementTag() = false
    override fun getAttributeCount() = r!!.attributeCount
    override fun getAttributeNamespace(index: Int) = ""
    override fun getAttributeName(index: Int): String = r!!.getAttributeLocalName(index)
    override fun getAttributePrefix(index: Int): String? = null
    override fun getAttributeType(index: Int) = "CDATA"
    override fun isAttributeDefault(index: Int) = false
    override fun getAttributeValue(index: Int): String = r!!.getAttributeValue(index)
    override fun nextToken() = next()
    override fun require(type: Int, namespace: String?, name: String?) {}
    override fun nextTag(): Int { var t = next(); while (t == XmlPullParser.TEXT && isWhitespace) t = next(); return t }
}
