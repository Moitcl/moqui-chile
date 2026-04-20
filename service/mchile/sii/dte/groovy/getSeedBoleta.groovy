import org.w3c.dom.*

import javax.xml.parsers.*
import org.xml.sax.SAXException;

semilla = "0";
try {
    URL urlObject = new URL(urlSolicitud);
    InputStream inp = urlObject.openStream();
    try {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document document = builder.parse(inp);
        document.getDocumentElement().normalize();

        NodeList nList = document.getElementsByTagName("SII:RESP_BODY");

        for (int temp = 0; temp < nList.getLength(); temp++) {
            Node node = nList.item(temp);
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                Element element = (Element) node;
                semilla = element.getElementsByTagName("SEMILLA").item(0).getTextContent();
            }
        }
    } finally {
        inp.close()
    }
} catch(IOException ioe) {
    ioe.printStackTrace();
} catch (ParserConfigurationException pce) {
    pce.printStackTrace();
} catch (SAXException sae) {
    sae.printStackTrace();
}
return