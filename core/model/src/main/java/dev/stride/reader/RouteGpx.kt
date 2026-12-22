package dev.stride.reader

import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

// Preserve the original GPX, including elevation, waypoints and metadata. Reject HTML or partial downloads.
class RouteGpx(val xml: String) {
    var points = 0
        private set
    init {
        require("<!DOCTYPE" !in xml)
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        parser.parse(InputSource(xml.reader()), object : DefaultHandler() {
            var root = true
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (root) {
                    require(localName == "gpx")
                    root = false
                }
                if (localName == "trkpt" || localName == "rtept") {
                    require(attributes.getValue("lat").toDouble() in -90.0..90.0)
                    require(attributes.getValue("lon").toDouble() in -180.0..180.0)
                    points++
                }
            }
        })
        require(points >= 2)
    }
}
