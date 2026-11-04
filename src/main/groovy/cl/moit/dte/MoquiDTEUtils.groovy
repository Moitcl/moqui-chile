package cl.moit.dte

import org.apache.fop.apps.io.ResourceResolverFactory
import org.apache.xmlgraphics.io.Resource
import org.apache.xmlgraphics.io.ResourceResolver
import org.moqui.BaseArtifactException
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.moqui.entity.EntityCondition
import org.moqui.resource.ResourceReference
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NamedNodeMap
import org.w3c.dom.NodeList
import org.w3c.dom.ls.LSInput
import org.w3c.dom.ls.LSResourceResolver
import org.xml.sax.SAXException

import javax.xml.XMLConstants
import javax.xml.crypto.*
import javax.xml.crypto.dsig.*
import javax.xml.crypto.dsig.dom.DOMSignContext
import javax.xml.crypto.dsig.dom.DOMValidateContext
import javax.xml.crypto.dsig.keyinfo.KeyInfo
import javax.xml.crypto.dsig.keyinfo.KeyInfoFactory
import javax.xml.crypto.dsig.keyinfo.KeyValue
import javax.xml.crypto.dsig.keyinfo.X509Data
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec
import javax.xml.crypto.dsig.spec.TransformParameterSpec
import javax.xml.namespace.NamespaceContext
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import javax.xml.transform.*
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.Schema
import javax.xml.validation.SchemaFactory
import javax.xml.validation.Validator
import javax.xml.xpath.XPath
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathExpression
import javax.xml.xpath.XPathFactory
import java.math.RoundingMode
import java.security.*
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.sql.Timestamp
import java.text.SimpleDateFormat
import java.util.regex.Matcher
import java.util.regex.Pattern

class MoquiDTEUtils {

    protected final static Logger logger = LoggerFactory.getLogger(MoquiDTEUtils.class)

    // Cached thread-safe factory instances to prevent metaspace growth from repeated factory instantiation
    private static final TransformerFactory cachedTransformerFactory = TransformerFactory.newInstance()
    private static final DocumentBuilderFactory cachedDocBuilderFactory = createCachedDocBuilderFactory()
    private static final DocumentBuilderFactory cachedCanonicalDocBuilderFactory = createCachedCanonicalDocBuilderFactory()

    private static DocumentBuilderFactory createCachedDocBuilderFactory() {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
        factory.setNamespaceAware(true)
        factory.setIgnoringElementContentWhitespace(false)
        factory.setValidating(false)
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-dtd-grammar", false)
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        return factory
    }

    private static DocumentBuilderFactory createCachedCanonicalDocBuilderFactory() {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
        factory.setNamespaceAware(true)
        factory.setIgnoringElementContentWhitespace(true)
        factory.setIgnoringComments(true)
        return factory
    }

    // Maps a quantityUomId to the abbreviation SII expects in UnmdItem/Subcantidad text (same
    // mapping already used inline below for the main item uom).
    private static String resolveSiiUomAbbrev(String quantityUomId) {
        if (!quantityUomId) return null
        switch (quantityUomId) {
            case 'OTH_ea': return "UN"
            case 'TF_hr': return "Hora"
            case 'TF_mon': return "Mes"
            case 'WT_kg': return "Kgs"
            case 'WT_g': return "grms"
            case 'LEN_m': return "Mtr"
            case 'VLIQ_L': return "Ltr"
            case 'VDRY_m3': return "MCUB"
            case 'OTH_pair': return "PAR"
            case 'WT_kn': return "KN"
            default: return null
        }
    }

    public static HashMap<String, Object> prepareDetails(ExecutionContext ec, String fiscalTaxDocumentTypeEnumId, List<HashMap> detailList, String detailType, String issuerPartyId, BigDecimal vatTaxRate) throws BaseArtifactException {
        return prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, detailType, null, issuerPartyId, false, false, vatTaxRate)
    }

    public static HashMap<String, Object> prepareDetails(ExecutionContext ec, String fiscalTaxDocumentTypeEnumId, List<HashMap> detailList, String detailType, Integer codRef, String issuerPartyId, BigDecimal vatTaxRate) throws BaseArtifactException {
        return prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, detailType, codRef, issuerPartyId, false, false, vatTaxRate)
    }

    public static HashMap<String, Object> prepareDetails(ExecutionContext ec, String fiscalTaxDocumentTypeEnumId, List<HashMap> detailList, String detailType, String issuerPartyId, Boolean preciosIncluyenIva, BigDecimal vatTaxRate) throws BaseArtifactException {
        return prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, detailType, null, issuerPartyId, preciosIncluyenIva, false, vatTaxRate)
    }

    public static HashMap<String, Object> prepareDetails(ExecutionContext ec, String fiscalTaxDocumentTypeEnumId, List<HashMap> detailList, String detailType, String issuerPartyId, Boolean preciosIncluyenIva, Boolean generarXmlConMontosBrutos, BigDecimal vatTaxRate) throws BaseArtifactException {
        return prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, detailType, null, issuerPartyId, preciosIncluyenIva, generarXmlConMontosBrutos, vatTaxRate)
    }

    public static HashMap<String, Object> prepareDetails(ExecutionContext ec, String fiscalTaxDocumentTypeEnumId, List<HashMap> detailList, String detailType, Integer codRef, String issuerPartyId, Boolean preciosIncluyenIva, Boolean generarXmlConMontosBrutos, BigDecimal vatTaxRate) throws BaseArtifactException {
        List detalleList = []
        // Text Correction DTEs have no detail list
        if ((detailList == null || detailList.size()) == 0 && codRef == 2) {
            if (detailType == "InvoiceItem" || detailType == "DebitoItem") {
                Map detailMap = [:]
                detailMap.numeroLinea = 1
                detailMap.nombreItem = "Corrige Dato Receptor"
                detailMap.priceItem = 0.000001
                detailMap.montoItem = 0
                detalleList.add(detailMap)
                return [detalleList: detalleList, totalNeto: 0, totalExento: 0, numberExentos: 0, numberAfectos: 0, totalIva:0]
            }
        }

        int i = 0
        // Unrounded totals - precise mathematical calculations
        BigDecimal totalNeto = null
        BigDecimal totalNetoRounded = null
        BigDecimal totalBruto = null
        BigDecimal totalBrutoRounded = null
        BigDecimal totalIva = null
        BigDecimal totalExento = null
        BigDecimal totalExentoRounded = null
        BigDecimal totalExentoClp = null
        int numberAfectos = 0
        int numberExentos = 0
        BigDecimal totalDescuentos = 0.0
        BigDecimal totalRecargos = 0.0
        BigDecimal totalDescuentosClp = 0.0
        BigDecimal totalRecargosClp = 0.0
        String originCurrencyUomId = null
        if (vatTaxRate == null)
            throw new BaseArtifactException("No vatTaxRate given")

        List singleDet = null
        detailList.each { detailEntryObj ->
            Map detailEntry = (detailEntryObj instanceof EntityValue) ? detailEntryObj.getMap() : detailEntryObj
            String nombreItem = detailEntry.description
            Map otraMoneda = null
            if (detailType.equals("OrderItem"))
                nombreItem = detailEntry.itemDescription
            if (detailEntry.itemTypeEnumId == "ItemVatTax") {
                totalIva = (totalIva?:0) + detailEntry.amount * (detailEntry.quantity?:1)
                return
            }
            if (nombreItem == null || nombreItem.trim() == '') {
                EntityValue productEv = ec.entity.find("mantle.product.Product").condition("productId", detailEntry.productId).one()
                nombreItem = productEv ? productEv.productName : ''
            }
            if ((!detailEntry.detailedDescription) && detailEntry.descripcionItem)
                detailEntry.detailedDescription = detailEntry.descripcionItem
            if (nombreItem == null || nombreItem.trim() == '') {
                // Put detailed description as name
                nombreItem = detailEntry.detailedDescription
                // Do not duplicate detailedDescription if it fits completely within name
                if (detailEntry.detailedDescription != null && detailEntry.detailedDescription.length() <= 80)
                    detailEntry.detailedDescription = ""
            }
            if (nombreItem == null || nombreItem.trim() == '') {
                if (fiscalTaxDocumentTypeEnumId in ['Ftdt-33', 'Ftdt-34', 'Ftdt-39', 'Ftdt-41', 'Ftdt-56', 'Ftdt-61', 'Ftdt-111', 'Ftdt-112'])
                    throw new BaseArtifactException("Item ${i} no tiene nombre")
                nombreItem = " "
            }
            if (nombreItem.length() > 80) {
                ec.logger.info("Truncando descripción a 80 caracteres")
                nombreItem = nombreItem.substring(0, 80)
            }
            BigDecimal quantity = (BigDecimal)detailEntry.quantity
            BigDecimal montoDescuento = (BigDecimal)detailEntry.montoDescuento
            BigDecimal montoRecargo = (BigDecimal)detailEntry.montoRecargo
            BigDecimal montoDescuentoClp = null
            BigDecimal montoRecargoClp = null
            BigDecimal montoDescuentoOriginCurrency = (BigDecimal)detailEntry.montoDescuentoOriginCurrency
            BigDecimal montoRecargoOriginCurrency = (BigDecimal)detailEntry.montoRecargoOriginCurrency
            BigDecimal porcentajeDescuento = (BigDecimal)detailEntry.porcentajeDescuento
            BigDecimal porcentajeRecargo = (BigDecimal)detailEntry.porcentajeRecargo
            BigDecimal ajusteDecimal = (BigDecimal)detailEntry.ajusteDecimal
            String uom = null
            if (detailEntry.unidad) {
                uom = detailEntry.unidad
            } else if (!detailType.equals("ShipmentItem")) {
                if (detailEntry.quantityUomId.equals('OTH_ea'))
                    uom = "UN"
                else if (detailEntry.quantityUomId.equals('TF_hr'))
                    uom = "Hora"
                else if (detailEntry.quantityUomId.equals('TF_mon'))
                    uom = "Mes"
                else if (detailEntry.quantityUomId.equals('WT_kg'))
                    uom = "Kgs"
                else if (detailEntry.quantityUomId.equals('WT_g'))
                    uom = "grms"
                else if (detailEntry.quantityUomId.equals('LEN_m'))
                    uom = "Mtr"
                else if (detailEntry.quantityUomId.equals('VLIQ_L'))
                    uom = "Ltr"
                else if (detailEntry.quantityUomId.equals('VDRY_m3'))
                    uom = "MCUB"
                else if (detailEntry.quantityUomId.equals('OTH_pair'))
                    uom = "PAR"
                else if (detailEntry.quantityUomId.equals('WT_kn'))
                    uom = "KN"
            }
            Boolean itemAfecto = null
            if (fiscalTaxDocumentTypeEnumId in ['Ftdt-110', 'Ftdt-111', 'Ftdt-112'])
                itemAfecto = false
            else if (detailEntry.afecto != null) {
                itemAfecto = detailEntry.afecto as Boolean
            } else if (detailEntry.productId) {
                    Map<String, Object> afectoOutMap = ec.service.sync().name("mchile.sii.dte.DteInternalServices.check#Afecto").parameters([issuerPartyId: issuerPartyId, productId: detailEntry.productId]).call()
                    itemAfecto = afectoOutMap.afecto
            } else {
                String productDefaultExento = ec.service.sync().name("mantle.party.PartyServices.get#PartySettingValue").parameters([partyId: issuerPartyId, partySettingTypeId: 'moit.dte.ProductDefaultIsExento']).call().settingValue
                itemAfecto = productDefaultExento != 'true'
            }

            BigDecimal priceItem = null
            BigDecimal totalItem = 0.0
            BigDecimal totalItemUnrounded = null
            BigDecimal totalItemClp = 0.0
            if (detailType == "ShipmentItem" && detailEntry.shipmentId) {
                //ec.logger.info("handling price for productId ${detailEntry.productId}")
                BigDecimal manualPrecioUnitario = detailEntry.precioUnitario as BigDecimal
                if (manualPrecioUnitario != null) {
                    // Manual Precio Unitario entered in the "Agregar Item" dialog (ticket #107535):
                    // use it directly, skipping the catalog-price lookup and ShipmentItemSource
                    // traversal entirely for pricing purposes (uom resolution, below, is unaffected).
                    priceItem = manualPrecioUnitario
                    totalItem = quantity * manualPrecioUnitario
                } else {
                    BigDecimal quantityHandled = 0
                    EntityValue shipment = ec.entity.find("mantle.shipment.Shipment").condition("shipmentId", detailEntry.shipmentId).one()
                    Timestamp shipmentDate = shipment.estimatedShipDate ?: shipment.shipAfterDate ?: shipment.entryDate ?: ec.user.nowTimestamp
                    List<EntityValue> sisList = ec.entity.find("mantle.shipment.ShipmentItemSource").condition([shipmentId: detailEntry.shipmentId, productId: detailEntry.productId]).list()
                    if (sisList) {
                        sisList.each { sis ->
                            EntityValue item
                            if (sis.invoiceId) {
                                item = ec.entity.find("mantle.account.invoice.InvoiceItem").condition([invoiceId: sis.invoiceId, invoiceItemSeqId: sis.invoiceItemSeqId]).one()
                                totalItem = totalItem + sis.quantity * item.amount
                            } else if (sis.orderId) {
                                item = ec.entity.find("mantle.account.order.OrderItem").condition([orderId: sis.orderId, orderItemSeqId: sis.orderItemSeqId]).one()
                                totalItem = totalItem + sis.quantity * item.unitAmount
                            }
                            if (!item) {
                                Map<String, Object> priceMap = ec.service.sync().name("mantle.product.PriceServices.get#ProductPrice")
                                        .parameters([productId: detailEntry.productId, quantity: sis.quantity, validDate: shipmentDate]).call()
                                if (priceMap?.price == null)
                                    throw new BaseArtifactException("No se encontró precio para el producto ${detailEntry.productId} del envío ${detailEntry.shipmentId}")
                                totalItem = totalItem + sis.quantity * priceMap.price
                                item = priceMap.productPriceId ? ec.entity.find("mantle.product.ProductPrice").condition("productPriceId", priceMap.productPriceId).one() : null
                            }
                            quantityHandled = quantityHandled + sis.quantity
                            if (item?.quantityUomId?.equals('TF_hr'))
                                uom = "Hora"
                            else if (item?.quantityUomId?.equals('TF_mon'))
                                uom = "Mes"
                            else if (item?.quantityUomId?.equals('WT_kg'))
                                uom = "Kgs"
                        }
                    }
                    if (quantityHandled < quantity) {
                        ec.logger.info("pending ${quantity - quantityHandled} out of ${quantity}")
                        Map<String, Object> priceMap = ec.service.sync().name("mantle.product.PriceServices.get#ProductPrice").parameters([productId: detailEntry.productId, quantity: quantity, validDate: shipmentDate]).call()
                        if (priceMap?.price == null)
                            throw new BaseArtifactException("No se encontró precio para el producto ${detailEntry.productId} del envío ${detailEntry.shipmentId}")
                        totalItem = totalItem + (quantity - quantityHandled) * priceMap.price
                    }
                    priceItem = totalItem / quantity as BigDecimal
                }
                // Fallback when no order/invoice-linked ShipmentItemSource determined a uom above (the
                // case for a ShipmentItem added via "Nuevo Traslado" -> "Agregar Item", never linked to
                // any order/invoice): reuse the item's own pesoVolumenUomId (MoquiChile extended
                // field, set via the dialog's "Unidad" field) as the best available unit for UnmdItem.
                if (uom == null && detailEntry.pesoVolumenUomId) {
                    uom = resolveSiiUomAbbrev(detailEntry.pesoVolumenUomId as String)
                }
                totalItem = totalItem - (montoDescuento ?: 0) + (montoRecargo ?: 0)
                totalItemUnrounded = totalItem
                totalItem = totalItem.setScale(0, java.math.RoundingMode.HALF_UP) as Long
            } else if (detailType == "DebitoItem") {
                if (codRef == 2) {
                    quantity = null
                    priceItem = null
                    nombreItem = "Corrige Dato Receptor"
                    totalItem = 0
                } else {
                    priceItem = detailEntry.amount
                    totalItem = (quantity ?: 1) * (priceItem ?: 0) - (montoDescuento ?: 0) + (montoRecargo ?: 0)
                    totalItemUnrounded = totalItem
                }
            } else if (detailType == "ReturnItem") {
                if (codRef == 2) {
                    quantity = null
                    priceItem = null
                    nombreItem = "Corrige Dato Receptor"
                    totalItem = 0
                    totalItemUnrounded = totalItem
                } else {
                    priceItem = detailEntry.returnPrice as BigDecimal
                }
            } else if (detailType == "OrderItem") {
                priceItem = detailEntry.unitAmount as BigDecimal
                totalItem = (quantity ?: 1) * (priceItem ?: 0) - (montoDescuento ?: 0) + (montoRecargo ?: 0) + (ajusteDecimal ?: 0)
                totalItemUnrounded = totalItem
            } else if (detailType == "InvoiceItem") {
                if (detailEntry.originCurrencyUomId || originCurrencyUomId) {
                    if (!detailEntry.originCurrencyUomId)
                        throw new BaseArtifactException("Some but not all items have originCurrencyUomId")
                    if (!detailEntry.originAmount)
                        throw new BaseArtifactException("Item ${detailEntry.invoiceItemSeqId} has originCurrencyUomId but no originAmount")
                    if (originCurrencyUomId == null || originCurrencyUomId == detailEntry.originCurrencyUomId)
                        originCurrencyUomId = detailEntry.originCurrencyUomId
                    else
                        throw new BaseArtifactException("Multiple originCurrencyUomId values found: ${originCurrencyUomId}, ${detailEntry.originCurrencyUomId}")
                    montoDescuentoClp = montoDescuento
                    montoRecargoClp = montoRecargo
                    BigDecimal priceItemClp = detailEntry.amount as BigDecimal
                    totalItemClp = (quantity ?: 1) * (priceItemClp ?: 0) - (montoDescuentoClp ?: 0) + (montoRecargo ?: 0) + (ajusteDecimal ?: 0)
                    montoDescuento = montoDescuentoOriginCurrency
                    montoRecargo = montoRecargoOriginCurrency
                    priceItem = detailEntry.originAmount as BigDecimal
                    totalItem = (quantity ?: 1) * (priceItem ?: 0) - (montoDescuento ?: 0) + (montoRecargo ?: 0)
                } else {
                    priceItem = detailEntry.amount as BigDecimal
                    totalItem = (quantity ?: 1) * (priceItem ?: 0) - (montoDescuento ?: 0) + (montoRecargo ?: 0) + (ajusteDecimal ?: 0)
                }
                totalItemUnrounded = totalItem
            } else {
                priceItem = detailEntry.amount as BigDecimal
                totalItem = (quantity ?: 1) * (priceItem ?: 0) - (montoDescuento ?: 0) + (montoRecargo ?: 0) + (ajusteDecimal ?: 0)
                totalItemUnrounded = totalItem
            }

            // Bidirectional price conversion based on input format and desired XML output
            // Track net amount separately for totalNeto accumulation (always needs net value)
            BigDecimal netAmount = totalItem
            BigDecimal unroundedNetAmount = totalItemUnrounded  // Preserve truly unrounded net for accumulation

            if (itemAfecto && detailEntry.itemTypeEnumId != "ItemVatTax") {
                if (preciosIncluyenIva) {
                    BigDecimal vatAmount = totalItemUnrounded / (1+vatTaxRate)
                    unroundedNetAmount = totalItemUnrounded / (1+vatTaxRate)
                    netAmount = unroundedNetAmount.setScale(0, RoundingMode.HALF_UP)

                    if (!generarXmlConMontosBrutos) {
                        totalItem = netAmount
                        priceItem = detailEntry.amount / (1+vatTaxRate)
                    }
                } else if (generarXmlConMontosBrutos) {
                    // Convert unit price to gross first, then compute MontoItem = round(PrcItem × QtyItem)
                    // Round priceItem to 6 decimal places to avoid floating-point precision issues
                    // (e.g., 836.134... × 1.19 = 994.999999... should become 995.000000)
                    // Skip ajusteDecimal: in gross mode, round(qty × grossPrice) naturally produces the
                    // correct MontoItem. Any ±1 peso rounding discrepancy is handled by a post-hoc
                    // adjustment in generaFactura.groovy against invoice.invoiceTotal.
                    priceItem = (priceItem * (1+vatTaxRate)).setScale(6, RoundingMode.HALF_UP)
                    totalItem = ((quantity ?: 1) * priceItem).setScale(0, RoundingMode.HALF_UP)
                }
            }

            if (montoDescuento)
                totalDescuentos += montoDescuento
            if (montoRecargo)
                totalRecargos += montoRecargo
            if (montoDescuentoClp)
                totalDescuentosClp += montoDescuentoClp
            if (montoRecargoClp)
                totalRecargosClp += montoRecargoClp

            if (itemAfecto)
                numberAfectos++
            else
                numberExentos++

            // Agrego detalles
            Map detailMap = [:]
            detalleList.add(detailMap)
            detailMap.numeroLinea = i + 1
            if (detailEntry.codigos) {
                detailMap.codigoItem = detailEntry.codigos
            } else if (detailEntry.productId)
                detailMap.codigoItem = [[tipoCodigo: 'INT1', valorCodigo: detailEntry.productId]]
            detailMap.nombreItem = nombreItem
            if (detailEntry.detailedDescription)
                detailMap.descripcionItem = detailEntry.detailedDescription
            if (detailEntry.cantidadDocumentosLiquidados)
                detailMap.cantidadDocumentosLiquidados = detailEntry.cantidadDocumentosLiquidados
            if (detailEntry.tipoDocumentoLiquidacion)
                detailMap.tipoDocumentoLiquidacion = detailEntry.tipoDocumentoLiquidacion
            if (quantity != null)
                detailMap.quantity = quantity
            if (uom != null) {
                if (uom.length() > 4)
                    uom = uom.substring(0,4)
                detailMap.uom = uom
            }
            if (priceItem != null && (detailType != "ShipmentItem" || Math.round(priceItem) != 0)) {
                if (priceItem < 0)
                    detailMap.priceItem = priceItem*-1
                else
                    detailMap.priceItem = priceItem
            }
            // ASSUMPTION (flagged for Jens to verify against the Res. 154 field mapping): DTE_v10.xsd
            // has no dedicated per-line weight/volume tag. QtyRef/UnmdRef ("Cantidad/Unidad de Medida
            // de Referencia", already read by generaFactura.groovy from cantidadUnidadReferencia/
            // unidadMedidaReferencia, no groovy change needed) is the closest schema fit: an
            // alternate-unit quantity for the same line, which is how Chilean DTEs already express a
            // per-unit item's weight (e.g. variable-weight products sold by unit).
            if (detailType == "ShipmentItem" && detailEntry.pesoVolumen != null) {
                detailMap.cantidadUnidadReferencia = detailEntry.pesoVolumen as BigDecimal
                String pesoVolumenUomAbbrev = resolveSiiUomAbbrev(detailEntry.pesoVolumenUomId as String)
                if (pesoVolumenUomAbbrev) detailMap.unidadMedidaReferencia = pesoVolumenUomAbbrev
            }


            // Round totalItem and netAmount to ensure sum(MontoItems) == MntTotal
            // MontoItem will be rounded when written to XML, so we must accumulate rounded values
            BigDecimal roundedTotalItem = totalItem.setScale(0, RoundingMode.HALF_UP)
            BigDecimal roundedNetAmount = netAmount.setScale(0, RoundingMode.HALF_UP)

            detailMap.montoItem = roundedTotalItem
            if (itemAfecto) {
                if (detailType == "ShipmentItem") {
                    totalIva = (totalIva ?: 0.0) + (roundedTotalItem * vatTaxRate)
                }

                // Accumulate UNROUNDED net totals (precise mathematical calculations)
                totalNeto = (totalNeto ?: 0.0) + unroundedNetAmount
                totalNetoRounded = (totalNetoRounded ?: 0.0) + roundedNetAmount

                // Calculate and accumulate UNROUNDED gross amounts (net + VAT)
                BigDecimal unroundedGrossAmount
                BigDecimal roundedGrossAmount
                if (generarXmlConMontosBrutos || preciosIncluyenIva) {
                    // Already have gross amount (unrounded totalItem before it was rounded)
                    unroundedGrossAmount = totalItem
                    roundedGrossAmount = roundedTotalItem
                } else {
                    // Calculate gross from unrounded net
                    Map grossCalcUnrounded = ec.service.sync().name("mchile.TaxServices.calculate#GrossFromNetPrice")
                        .parameter("netPrice", unroundedNetAmount).call()
                    unroundedGrossAmount = grossCalcUnrounded.grossPrice
                    roundedGrossAmount = grossCalcUnrounded.grossPrice.setScale(0, RoundingMode.HALF_UP)
                }
                totalBruto = (totalBruto ?: 0.0) + unroundedGrossAmount
                totalBrutoRounded = (totalBrutoRounded ?: 0.0) + roundedGrossAmount
            } else {
                totalExento = (totalExento ?: 0.0) + totalItem
                totalExentoRounded = (totalExentoRounded ?: 0.0) + roundedTotalItem
                if (totalItemClp)
                    totalExentoClp = (totalExentoClp ?: 0.0) + totalItemClp
                detailMap.indicadorExento = 1
            }
            if (detailType == "ReturnItem" && codRef == 2) {
                if (singleDet == null)
                    singleDet = [detailMap]
                return
            }
            if (detailType == "DebitoItem" && codRef == 2) {
                if (singleDet == null)
                    singleDet = [detailMap]
                return
            }
            if (porcentajeDescuento)
                detailMap.porcentajeDescuento = porcentajeDescuento
            if (porcentajeRecargo)
                detailMap.porcentajeRecargo = porcentajeRecargo
            if (montoDescuento)
                detailMap.montoDescuento = montoDescuento
            if (montoRecargo)
                detailMap.montoRecargo = montoRecargo
            if (otraMoneda)
                detailMap.otraMoneda = otraMoneda
            i = i + 1
        }
        if (singleDet)
            detalleList = singleDet
        if (detailType == "ShipmentItem" && totalIva) {
            totalIva = totalIva.setScale(0, RoundingMode.HALF_UP)
        }

        return [detalleList: detalleList, totalNeto: totalNeto, totalNetoRounded: totalNetoRounded, totalBruto: totalBruto, totalBrutoRounded: totalBrutoRounded, totalIva:totalIva,
                totalExento: totalExento, totalExentoRounded: totalExentoRounded, totalExentoClp: totalExentoClp, numberExentos: numberExentos, numberAfectos: numberAfectos, totalDescuentos: totalDescuentos, totalRecargos: totalRecargos,
                totalDescuentosClp: totalDescuentosClp, totalRecargosClp: totalRecargosClp, originCurrencyUomId:originCurrencyUomId]
    }

    public static Map<String, Object> prepareReferences(ExecutionContext ec, List<HashMap> referenciaList, String rutEmisor, String tipoFactura) {
        List referenciaListOut = []
        String anulaBoleta = null
        String folioAnulaBoleta = null
        boolean dteExenta = false

        int i = 0
        referenciaList.each { referenciaEntryObj ->
            Map referenciaEntry = (referenciaEntryObj instanceof EntityValue) ? referenciaEntryObj.getMap() : referenciaEntryObj
            String folioRef = referenciaEntry.folio
            String codRef = null
            if (referenciaEntry.codigo)
                codRef = referenciaEntry.codigo as String
            else if (referenciaEntry.codigoReferenciaEnumId != null)
                codRef = ec.entity.find("moqui.basic.Enumeration").condition("enumId", referenciaEntry.codigoReferenciaEnumId).one().enumCode as String
            //codRef = ec.entity.find("moqui.basic.Enumeration").condition("enumId", referenciaEntry.codigoReferenciaEnumId).one().enumCode as Integer
            Timestamp fechaRef = referenciaEntry.fecha instanceof java.sql.Date ? new Timestamp(referenciaEntry.fecha.time) : referenciaEntry.fecha

            // Agrego referencias
            Map referenciaMap = [:]
            referenciaListOut.add(referenciaMap)
            referenciaMap.numeroLinea = i + 1
            referenciaMap.fecha = fechaRef
            if (referenciaEntry.indicadorGlobal)
                referenciaMap.indicadorGlobal = referenciaEntry.indicadorGlobal
            if (referenciaEntry.codigoVendedor)
                referenciaMap.codigoVendedor = referenciaEntry.codigoVendedor
            if (referenciaEntry.codigoCaja)
                referenciaMap.codigoCaja = referenciaEntry.codigoCaja
            if (referenciaEntry.razonReferencia != null)
                referenciaMap.razon = referenciaEntry.razonReferencia
            referenciaMap.folio = folioRef
            if (referenciaEntry.tipoDocumento) {
                referenciaMap.tipoDocumento = referenciaEntry.tipoDocumento
            } else if (referenciaEntry.fiscalTaxDocumentTypeEnumId.equals('Ftdt-0')) { // Used for Set de Pruebas SII
                referenciaMap.tipoDocumento = 'SET'
            } else if (referenciaEntry.fiscalTaxDocumentTypeEnumId) {
                Map<String, Object> codeOut = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode").parameters([fiscalTaxDocumentTypeEnumId: referenciaEntry.fiscalTaxDocumentTypeEnumId]).call()
                String tpoDocRef = codeOut.siiCode
                referenciaMap.tipoDocumento = tpoDocRef as String
                if (tipoFactura == '61' && (referenciaEntry.fiscalTaxDocumentTypeEnumId.equals("Ftdt-39") || referenciaEntry.tipoDocumento == '39'
                        || referenciaEntry.fiscalTaxDocumentTypeEnumId.equals("Ftdt-41") || referenciaEntry.tipoDocumento == '41') && codRef?.equals("1")) {
                    // Nota de crédito hace referencia a Boletas Electrónicas
                    anulaBoleta = 'true'
                    folioAnulaBoleta = referenciaEntry.folio.toString()
                }
            }
            // rutEmisorFolio se refiere al emisor del documento referenciado, rutEmisor es el rut del documento que va a referenciar al otro
            if (referenciaEntry.rutOtro)
                referenciaMap.rutOtro = referenciaEntry.rutOtro
            else if (referenciaEntry.rutEmisorFolio != null && referenciaEntry.rutEmisorFolio != rutEmisor) {
                // Sólo si el documento de referencia es de tipo tributario y fue emitido por otro contribuyente
                List documentosTributariosEnumIdList = ec.entity.find("moqui.basic.Enumeration").condition("parentEnumId", EntityCondition.IN, ['Ftdt-DT', 'Ftdt-DTE']).list().enumId
                if (referenciaEntry.fiscalTaxDocumentTypeEnumId in documentosTributariosEnumIdList)
                    referenciaMap.rutOtro = referenciaEntry.rutEmisorFolio
            }
            if (codRef != null)
                referenciaMap.codigo = codRef
            // TODO: ¿Por qué se asume que una Nota de Crédito es exenta al estar generando una nota de débito?
            if (referenciaEntry.fiscalTaxDocumentTypeEnumId.equals("Ftdt-34") || (tipoFactura == '56' && referenciaEntry.fiscalTaxDocumentTypeEnumId.equals("Ftdt-61"))) {
                dteExenta = true
            }

            i = i + 1
        }
        return [referenciaList: referenciaListOut, anulaBoleta: anulaBoleta, folioAnulaBoleta: folioAnulaBoleta, dteExenta: dteExenta]
    }

    public static boolean verifySignature(org.w3c.dom.Node doc, String xPathExpression, String dateXPathExpression) throws NoSuchAlgorithmException, InvalidKeyException,
            IOException, ParserConfigurationException, SAXException {
        verifySignature(doc, xPathExpression, dateXPathExpression, false)
    }
    public static boolean verifySignature(org.w3c.dom.Node doc, String xPathExpression, String dateXPathExpression, boolean verbose) throws NoSuchAlgorithmException, InvalidKeyException,
            IOException, ParserConfigurationException, SAXException {
        XPath xpath = XPathFactory.newInstance().newXPath()
        xpath.setNamespaceContext(new DefaultNamespaceContext().addNamespace("sii", "http://www.sii.cl/SiiDte"))
        XPathExpression expression
        Date signatureDate = null
        List<String> verifiedIdList = new LinkedList<String>()
        List<String> failedIdList = new LinkedList<String>()
        expression = xpath.compile(xPathExpression)
        NodeList nodes = (NodeList) expression.evaluate(doc, XPathConstants.NODESET)
        if (nodes == null || nodes.length < 1)
            throw new RuntimeException("Could not find any node using XPath expression ${xPathExpression}")

        nodes.each { org.w3c.dom.Node node ->
            if (dateXPathExpression != null) {
                expression = xpath.compile(dateXPathExpression)
                String signatureTimestamp = expression.evaluate(node, XPathConstants.STRING)
                SimpleDateFormat dateFormat = new SimpleDateFormat(signatureTimestamp.size() == 10 ? "yyyy-MM-dd": "yyyy-MM-dd'T'HH:mm:ss")
                signatureDate = dateFormat.parse(signatureTimestamp)
                logger.debug("got signatureTimestamp: ${signatureTimestamp}")
            }
            String signedElementId = ((Element)node).getAttribute("ID")
            ((Element)node).setIdAttributeNS(null, "ID", true)
            NodeList signatureNodeList = ((Element)node.getParentNode()).getElementsByTagNameNS("http://www.w3.org/2000/09/xmldsig#", "Signature");
            if (signatureNodeList == null || signatureNodeList.length < 1)
                throw (new SAXException("No se encuentra firma para verificacion"));
            org.w3c.dom.Element signatureElem = (org.w3c.dom.Element) signatureNodeList.item(signatureNodeList.length - 1);
            if (signatureElem == null) {
                throw (new SAXException("No se encuentra firma para verificacion"));
            }
            DOMValidateContext valContext = new DOMValidateContext(new X509KeySelector(), signatureElem)
            // Disable secure validation to allow RSA-SHA1 (required by Chilean SII DTE)
            valContext.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.FALSE)

            // Unmarshal the XMLSignature.
            XMLSignatureFactory fac = XMLSignatureFactory.getInstance("DOM");
            XMLSignature signature = fac.unmarshalXMLSignature(valContext);

            X509Certificate certificate = null;
            signature.keyInfo.content.each {
                if (it instanceof X509Data) {
                    X509Data xd = (X509Data) it;
                    Object[] entries = xd.getContent().toArray();
                    X509CRL crl = null;
                    for (int i = 0; ( i < entries.length); i++) {
                        if (entries[i] instanceof X509CRL) {
                            crl = (X509CRL) entries[i];
                        }
                        if (entries[i] instanceof X509Certificate) {
                            certificate = (X509Certificate) entries[i];
                            try {
                                certificate.checkValidity(signatureDate ?: new Date());
                            } catch (CertificateExpiredException expiredEx) {
                                logger.error("CERTIFICATE EXPIRED!");
                                return false;
                            } catch (CertificateNotYetValidException notYetValidEx) {
                                logger.error("CERTIFICATE NOT VALID YET!");
                                return false;
                            }
                        }
                    }
                }
            }

            if (certificate == null) {
                logger.error("No Certificate found")
                failedIdList.add(signedElementId)
                return
            }

            // Validate the XMLSignature.
            try {
                if (!signature.validate(valContext)) {
                    failedIdList.add(signedElementId)
                    return
                }
            } catch (XMLSignatureException e) {
                failedIdList.add(signedElementId)
                return
            }

            verifiedIdList.add(signedElementId)
        }
        int verifyCount = verifiedIdList.size()
        int failCount = failedIdList.size()
        int totalCount = verifyCount + failCount
        if (failCount == 0)
            logger.info("Checked ${verifyCount} signature${verifyCount > 1? 's': ''} successfully, ID${verifyCount > 1? ('s ' + verifiedIdList): ' ' + verifiedIdList.get(0)}")
        else
            logger.info("Checked ${totalCount} signature${totalCount > 1? 's': ''} , ${verifyCount} successful, ${failCount} failed: ID${failCount > 1? ('s ' + failedIdList): ' ' + failedIdList.get(0)}")
        return (failCount == 0);
    }

    public static class DefaultNamespaceContext implements NamespaceContext {
        private HashMap<String,String> keyMap = new HashMap<String,String>()

        public DefaultNamespaceContext addNamespace(String prefix, String uri) {
            keyMap.put(prefix, uri)
            return this
        }

        @Override
        String getNamespaceURI(String prefix) {
            return keyMap.get(prefix)
        }

        @Override
        String getPrefix(String namespaceURI) {
            keyMap.keySet().each { key, value ->
                if (value == namespaceURI)
                    return key
            }
            return null
        }

        @Override
        Iterator<String> getPrefixes(String namespaceURI) {
            LinkedList<String> prefixList = new LinkedList<String>()
            keyMap.keySet().each { key, value ->
                if (value == namespaceURI)
                    prefixList.add(key)
            }
            return prefixList
        }
    }

    public static class X509KeySelector extends KeySelector {
        public KeySelectorResult select(KeyInfo keyInfo,
                                        KeySelector.Purpose purpose,
                                        AlgorithmMethod method,
                                        XMLCryptoContext context)
                throws KeySelectorException {
            Iterator ki = keyInfo.getContent().iterator();
            while (ki.hasNext()) {
                XMLStructure info = (XMLStructure) ki.next();
                if (!(info instanceof X509Data))
                    continue;
                X509Data x509Data = (X509Data) info;
                Iterator xi = x509Data.getContent().iterator();
                while (xi.hasNext()) {
                    Object o = xi.next();
                    if (!(o instanceof X509Certificate))
                        continue;
                    final PublicKey key = ((X509Certificate)o).getPublicKey();
                    // Make sure the algorithm is compatible
                    // with the method.
                    if (algEquals(method.getAlgorithm(), key.getAlgorithm())) {
                        return new KeySelectorResult() {
                            public Key getKey() { return key; }
                        };
                    }
                }
            }
            throw new KeySelectorException("No key found!");
        }

        static boolean algEquals(String algURI, String algName) {
            if ((algName.equalsIgnoreCase("DSA") &&
                    algURI.equalsIgnoreCase(SignatureMethod.DSA_SHA1)) ||
                    (algName.equalsIgnoreCase("RSA") &&
                            algURI.equalsIgnoreCase(SignatureMethod.RSA_SHA1))) {
                return true;
            } else {
                return false;
            }
        }
    }

    public static byte[] sign(Document doc, String baseUri, PrivateKey pKey, X509Certificate cert, String uri, String tagName) {
        return sign(doc, baseUri, pKey, cert, uri, tagName, true)
    }
    public static byte[] sign(Document doc, String baseUri, PrivateKey pKey, X509Certificate cert, String uri, String tagName, boolean addPreamble) {
        try {
            NodeList nodes = doc.getElementsByTagName(tagName);
            if (tagName != "")
                ((Element) nodes.item(0)).setIdAttributeNS(null, "ID", true);

            String alg = pKey.getAlgorithm();
            if (!alg.equals(cert.getPublicKey().getAlgorithm()))
                throw (new Exception("ERROR DE ALGORITMO"));
            org.w3c.dom.Element root = doc.getDocumentElement();
            DOMSignContext dsc = new DOMSignContext(pKey, root);
            XMLSignatureFactory fac = XMLSignatureFactory.getInstance("DOM");
            javax.xml.crypto.dsig.Reference ref = fac.newReference(uri, fac.newDigestMethod(DigestMethod.SHA1, null), List.of(fac.newTransform (Transform.ENVELOPED, (TransformParameterSpec) null)), null, null);
            String signatureAlgorithm = null
            if (alg.equals("RSA")) {
                if (!((RSAPrivateKey) pKey).getModulus().equals(((RSAPublicKey) cert.getPublicKey()).getModulus()))
                    throw (new Exception("ERROR DE FIRMA RSA"));
                signatureAlgorithm = "http://www.w3.org/2000/09/xmldsig#rsa-sha1"
            } else if (alg.equals("DSA")) {
                signatureAlgorithm = "http://www.w3.org/2000/09/xmldsig#dsa-sha1"
            }
            SignedInfo si = fac.newSignedInfo(fac.newCanonicalizationMethod ("http://www.w3.org/TR/2001/REC-xml-c14n-20010315", (C14NMethodParameterSpec) null), fac.newSignatureMethod(signatureAlgorithm, null), List.of(ref));
            KeyInfoFactory kif = fac.getKeyInfoFactory();
            KeyValue kv = kif.newKeyValue(cert.getPublicKey());
            X509Data certData = kif.newX509Data(Collections.singletonList ( cert ));
            KeyInfo ki = kif.newKeyInfo(List.of(kv, certData));
            XMLSignature signature = fac.newXMLSignature(si, ki);
            signature.sign(dsc);

            return getRawXML(doc, addPreamble);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    public static byte[] getRawXML(org.w3c.dom.Node doc, boolean addPreamble) {
        return getRawXML(doc, "ISO-8859-1", addPreamble)
    }
    public static String getStringXML(org.w3c.dom.Node doc, boolean addPreamble) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (addPreamble)
                baos.write("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n".getBytes("UTF-8"));
            Transformer transformer
            synchronized (cachedTransformerFactory) {
                transformer = cachedTransformerFactory.newTransformer()
            }
            transformer.setOutputProperty(OutputKeys.INDENT, "no");
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.METHOD, "xml");
            transformer.transform(new DOMSource(doc), new StreamResult(baos));

            return new String(baos.toByteArray(), "UTF-8");
        } catch (TransformerConfigurationException e) {
            e.printStackTrace();
        } catch (TransformerException e) {
            e.printStackTrace();
        } catch (IOException e) {
            e.printStackTrace();
        }
        return null
    }
    public static byte[] getRawXML(org.w3c.dom.Node doc, String encoding) {
        return getRawXml(doc, encoding, true)
    }
    public static byte[] getRawXML(org.w3c.dom.Node doc, String encoding, boolean addPreamble) {
        try {
            String outAux = getStringXML(doc, addPreamble)
            return outAux?.getBytes(encoding)
        } catch (TransformerConfigurationException e) {
            e.printStackTrace();
        } catch (TransformerException e) {
            e.printStackTrace();
        } catch (IOException e) {
            e.printStackTrace();
        }
        return null
    }

    public static org.w3c.dom.Document parseDocument(byte[] entrada) {
        return parseDocument(new org.xml.sax.InputSource(new ByteArrayInputStream(entrada)), false);
    }

    /**
     * Parse with an OPT-IN encoding hint. Chilean SII DTEs are canonically ISO-8859-1, but some
     * documents (notably issued/emitted ones) ship WITHOUT an XML declaration, so the parser defaults
     * to UTF-8 and throws on Latin-1 bytes. This overload lets a caller supply the encoding to use.
     * Callers that pass defaultEncoding=null and forceEncoding=false get the EXACT previous behavior
     * (auto-detect) — no other document/caller is affected.
     *   - defaultEncoding: charset applied only when the document has no XML declaration.
     *   - forceEncoding:   apply defaultEncoding even when the document declares its own encoding.
     */
    public static org.w3c.dom.Document parseDocument(byte[] entrada, String defaultEncoding, boolean forceEncoding) {
        org.xml.sax.InputSource inputSource = new org.xml.sax.InputSource(new ByteArrayInputStream(entrada));
        if (defaultEncoding != null && (forceEncoding || !hasXmlDeclaration(entrada))) {
            inputSource.setEncoding(defaultEncoding);
        }
        return parseDocument(inputSource, false);
    }

    /** True when the bytes begin (past an optional BOM/whitespace) with an XML declaration "<?xml". */
    private static boolean hasXmlDeclaration(byte[] entrada) {
        int n = Math.min(entrada.length, 64)
        String head = new String(entrada, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1)
        return head.replaceFirst("^\\uFEFF", "").trim().startsWith("<?xml")
    }

    public static org.w3c.dom.Document parseDocument(InputStream inputStream) {
        return parseDocument(new org.xml.sax.InputSource(inputStream), false)
    }
    public static org.w3c.dom.Document parseDocument(InputStream inputStream, boolean validating) {
        return parseDocument(new org.xml.sax.InputSource(inputStream), validating)
    }
    public static org.w3c.dom.Document parseDocument(org.xml.sax.InputSource inputSource, boolean validating) {
        DocumentBuilderFactory factory
        if (validating) {
            String JAXP_SCHEMA_LANGUAGE = "http://java.sun.com/xml/jaxp/properties/schemaLanguage"
            String W3C_XML_SCHEMA = "http://www.w3.org/2001/XMLSchema"
            factory = DocumentBuilderFactory.newInstance()
            factory.setNamespaceAware(true)
            factory.setIgnoringElementContentWhitespace(false)
            factory.setValidating(true)
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-dtd-grammar", false)
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            factory.setAttribute(JAXP_SCHEMA_LANGUAGE, W3C_XML_SCHEMA)
        } else {
            factory = cachedDocBuilderFactory
        }

        DocumentBuilder builder;
        String errorMessage = ""
        try {
            synchronized (factory) {
                builder = factory.newDocumentBuilder()
            }
            Document doc = builder.parse(inputSource);
            return doc;
        } catch (ParserConfigurationException e) {
            e.printStackTrace();
            errorMessage = e.toString()
        } catch (SAXException e) {
            e.printStackTrace();
            errorMessage = e.toString()
        } catch (IOException e) {
            e.printStackTrace();
            errorMessage = e.toString()
        }
        throw new RuntimeException("Error al parsear: ${errorMessage}");
    }

    public static byte[] canonicalizeXml(org.w3c.dom.Node node) {
        try {
            if (node instanceof Document) {
                ((Document) node).normalizeDocument()
            } else if (node.getOwnerDocument() != null) {
                node.getOwnerDocument().normalizeDocument()
            }

            Transformer transformer
            synchronized (cachedTransformerFactory) {
                transformer = cachedTransformerFactory.newTransformer()
            }
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
            transformer.setOutputProperty(OutputKeys.INDENT, "no")
            transformer.setOutputProperty(OutputKeys.METHOD, "xml")
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")

            StringWriter sw = new StringWriter()
            transformer.transform(new DOMSource(node), new StreamResult(sw))
            String xmlString = sw.toString()

            DocumentBuilder db
            synchronized (cachedCanonicalDocBuilderFactory) {
                db = cachedCanonicalDocBuilderFactory.newDocumentBuilder()
            }
            Document doc = db.parse(new ByteArrayInputStream(xmlString.getBytes("UTF-8")))
            doc.normalizeDocument()

            ByteArrayOutputStream baos = new ByteArrayOutputStream()
            transformer.transform(new DOMSource(doc), new StreamResult(baos))

            return baos.toByteArray()

        } catch (Exception e) {
            logger.error("Error canonicalizing XML", e)
            throw new RuntimeException("Error canonicalizing XML: " + e.getMessage(), e)
        }
    }

    public static String canonicalizeXmlToString(org.w3c.dom.Node node) {
        return new String(canonicalizeXml(node), java.nio.charset.StandardCharsets.UTF_8)
    }

    public static boolean compareCanonicalXml(org.w3c.dom.Node node1, org.w3c.dom.Node node2) {
        try {
            byte[] canonical1 = canonicalizeXml(node1)
            byte[] canonical2 = canonicalizeXml(node2)
            return java.util.Arrays.equals(canonical1, canonical2)
        } catch (Exception e) {
            logger.error("Error comparing canonical XML", e)
            return false
        }
    }

    public static groovy.util.Node dom2GroovyNode(org.w3c.dom.Node node) {
        String xml = getStringXML(node, true)
        return dom2GroovyNode(xml)
    }
    public static groovy.util.Node dom2GroovyNode(String xml) {
        boolean validating = false
        boolean namespaceAware = false
        return new groovy.xml.XmlParser(validating, namespaceAware).parseText(xml)
    }

    public static String firmaTimbre(String datosTed, String privateKeyData) {
        //privateKeyData = privateKeyData.replace("-----BEGIN RSA PRIVATE KEY-----\n", "").replace("\n-----END RSA PRIVATE KEY-----", "")
        try {
            PrivateKey key = cl.moit.dte.KeyHelper.parseKey(privateKeyData)
            java.security.Signature sig = Signature.getInstance("SHA1WithRSA");
            sig.initSign(key)
            sig.update(datosTed.getBytes("ISO-8859-1"))
            return Base64.mimeEncoder.encodeToString(sig.sign())
        } catch (Exception ex) {
            throw new RuntimeException("Unable to recover private key..." + ex.getMessage());
        }
    }

    public static String verificaTimbre(String timbreXml, String firma, String publicKeyData) {
        publicKeyData = publicKeyData.replace("-----BEGIN PUBLIC KEY-----\n", "").replace("\n-----END PUBLIC KEY-----", "")
        KeyFactory keyFactory = KeyFactory.getInstance("RSA")
        byte[] keyBytes = Base64.mimeDecoder.decode(publicKeyData)
        RSAPublicKey publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(keyBytes))
        List rsaPublicKey = [modulus: publicKey.getModulus(), exponent: publicKey.getPublicExponent()]
    }

    /**
     * Verify the SII's FRMA signature over a CAF's DA block. {@code daBytes} MUST be the exact
     * {@code <DA>…</DA>} substring as delivered by the SII (ISO-8859-1, no re-serialization), and
     * {@code siiCertPem} the SII CAF-signing certificate (selected by the CAF's IDK). SHA1withRSA per
     * the SII spec. Returns true iff the signature is valid. Throws on a malformed cert/signature.
     */
    public static boolean verifyFrma(byte[] daBytes, String frmaBase64, String siiCertPem) throws GeneralSecurityException {
        PublicKey siiKey = cl.moit.dte.KeyHelper.parsePublicKey(siiCertPem)
        Signature sig = Signature.getInstance("SHA1withRSA")
        sig.initVerify(siiKey)
        sig.update(daBytes)
        return sig.verify(Base64.mimeDecoder.decode(frmaBase64))
    }

    /**
     * Verify that the CAF's key pair works: sign a nonce with the private key (RSASK) and verify it
     * with the SII-certified public key, given as the DA/RSAPK modulus and exponent (base64 bytes).
     * Returns true iff the round-trip succeeds. Throws on a malformed key.
     */
    public static boolean verifyKeyPair(String privateKeyData, byte[] modulusBytes, byte[] exponentBytes) throws GeneralSecurityException {
        PrivateKey priv = cl.moit.dte.KeyHelper.parseKey(privateKeyData)
        PublicKey pub = cl.moit.dte.KeyHelper.buildRsaPublicKey(modulusBytes, exponentBytes)
        byte[] nonce = "MOIT-CAF-keypair-check".getBytes("ISO-8859-1")
        Signature signer = Signature.getInstance("SHA1withRSA")
        signer.initSign(priv)
        signer.update(nonce)
        byte[] signed = signer.sign()
        Signature verifier = Signature.getInstance("SHA1withRSA")
        verifier.initVerify(pub)
        verifier.update(nonce)
        return verifier.verify(signed)
    }

    /**
     * Extract the human-readable message from a SII cvc_cgi timbraje page: the text inside
     * {@code <font class="texto">…</font>}, with inner tags stripped, common HTML entities decoded and
     * whitespace collapsed. These pages carry several such blocks; returns the longest meaningful one
     * (the actual message), or null if none is found.
     */
    public static String extractSiiTextoMessage(String html) {
        if (html == null) return null
        String best = null
        def m = (html =~ /(?is)<font\s+class="texto"[^>]*>(.*?)<\/font>/)
        while (m.find()) {
            String t = decodeSiiHtmlMessage(m.group(1))
            if (t && (best == null || t.length() > best.length())) best = t
        }
        return best
    }

    private static String decodeSiiHtmlMessage(String text) {
        if (text == null) return null
        String t = text.replaceAll('(?i)<br\\s*/?>', ' ').replaceAll(/<[^>]+>/, ' ')
        t = t.replace('&aacute;', 'á').replace('&eacute;', 'é').replace('&iacute;', 'í')
             .replace('&oacute;', 'ó').replace('&uacute;', 'ú').replace('&ntilde;', 'ñ')
             .replace('&Aacute;', 'Á').replace('&Eacute;', 'É').replace('&Iacute;', 'Í')
             .replace('&Oacute;', 'Ó').replace('&Uacute;', 'Ú').replace('&Ntilde;', 'Ñ')
             .replace('&nbsp;', ' ').replace('&lt;', '<').replace('&gt;', '>').replace('&amp;', '&')
        t = t.replaceAll(/\s+/, ' ').trim()
        return t.isEmpty() ? null : t
    }

    /**
     * Obtiene el RUT desde un certificado digital. Busca en la extension
     * 2.5.29.17
     *
     * @param x509
     * @return
     */
    public static String getRutFromCertificate(X509Certificate x509) {
        if (x509 == null)
            return null
        String rut = null
        Pattern p = Pattern.compile("[\\d]{6,8}-[\\dkK]")
        Matcher m = p.matcher(new String(x509.getExtensionValue("2.5.29.17")))
        if (m.find())
            rut = m.group()
        return rut
    }

    public static void validateDocumentSii(ExecutionContext ec, byte[] docBytes, String schemaUri) throws SAXException {
        String schemaPrefix = "http://www.sii.cl/SiiDte "
        String schemaPrefixLocation = "component://MoquiChile/resource/dte/schemas/"
        ResourceReference rr = null
        if (schemaUri.startsWith(schemaPrefix)) {
            if (schemaUri.length() <= schemaPrefix.length())
                throw new RuntimeException("Unknown schema: ${schemaUri}")
            String fileName = schemaUri.substring(schemaPrefix.length())
            String schemaLocation = "${schemaPrefixLocation}${fileName}"
            rr = ec.resource.getLocationReference(schemaLocation)
            if (rr == null || !rr.exists)
                throw new RuntimeException("Failed to open schema: ${schemaUri} (attempted to find it at ${schemaLocation})")

        } else
            throw new RuntimeException("Unknown schema: ${schemaUri}")
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        ResourceResolver resolver = new LocalResourceResolver(ec, schemaPrefix, schemaPrefixLocation, ResourceResolverFactory.createDefaultResourceResolver())
        factory.setResourceResolver(resolver)
        StreamSource schemaSource = new StreamSource(rr.openStream())
        Schema schema = factory.newSchema(schemaSource)
        Validator validator = schema.newValidator()
        validator.setResourceResolver(resolver)
        Source docSource = new StreamSource(new ByteArrayInputStream(docBytes))
        validator.validate(docSource)
    }

    static class LocalResourceResolver implements ResourceResolver, LSResourceResolver{
        protected ExecutionContext ec
        protected String prefix
        protected String prefixLocation
        protected ResourceResolver defaultResolver

        LocalResourceResolver(ExecutionContext ec, String prefix, String prefixLocation, ResourceResolver defaultResolver) {
            this.ec = ec
            this.prefix = prefix
            this.prefixLocation = prefixLocation
            this.defaultResolver = defaultResolver
        }

        OutputStream getOutputStream(URI uri) throws IOException {
            String uriString = uri.toString()
            logger.info("Resolving for outputStream ${uriString}")
            return defaultResolver?.getOutputStream(uri)
        }

        Resource getResource(URI uri) throws IOException {
            String uriString = uri.toString()
            logger.info("Resolving ${uriString}")
            if (uriString.startsWith(prefix) && uriString.length() > prefix.length()) {
                String fileName = uriString.substring(prefix.length())
                String schemaLocation = "${prefixLocation}${fileName}"
                ResourceReference rr = ec.resource.getLocationReference(schemaLocation)
                if (rr?.exists)
                    return new Resource(rr.openStream())
            }
            return defaultResolver?.getResource(uri)
        }

        @Override
        LSInput resolveResource(String type, String namespaceURI, String publicId, String systemId, String baseURI) {
            ResourceReference rr = null
            if (type != "http://www.w3.org/2001/XMLSchema")
                return null
            if (namespaceURI == "http://www.sii.cl/SiiDte" || namespaceURI == "http://www.w3.org/2000/09/xmldsig#" || namespaceURI == "http://www.sii.cl/SiiLce") {
                rr = ec.resource.getLocationReference(prefixLocation + systemId)
            }

            if (rr?.exists)
                return new LocalLSInput(rr.openStream())
            return null
        }
    }

    static class LocalLSInput implements LSInput {

        InputStream is

        LocalLSInput(InputStream is) {
            this.is = is
        }

        @Override
        Reader getCharacterStream() {
            return null
        }

        @Override
        void setCharacterStream(Reader characterStream) {
        }

        @Override
        InputStream getByteStream() {
            return is
        }

        @Override
        void setByteStream(InputStream byteStream) {
        }

        @Override
        String getStringData() {
            return null
        }

        @Override
        void setStringData(String stringData) {

        }

        @Override
        String getSystemId() {
            return null
        }

        @Override
        void setSystemId(String systemId) {

        }

        @Override
        String getPublicId() {
            return null
        }

        @Override
        void setPublicId(String publicId) {

        }

        @Override
        String getBaseURI() {
            return null
        }

        @Override
        void setBaseURI(String baseURI) {

        }

        @Override
        String getEncoding() {
            return null
        }

        @Override
        void setEncoding(String encoding) {

        }

        @Override
        boolean getCertifiedText() {
            return false
        }

        @Override
        void setCertifiedText(boolean certifiedText) {

        }
    }

    public static String getNamespace(org.w3c.dom.Node node) {
        Element root = null
        if (node instanceof Document) {
            root = node.getDocumentElement()
        } else
            root = node.getOwnerDocument().getDocumentElement()

        HashMap<String, String> namespaces = getAllAttributes(root)
        String prefix = getPrefix(node.getNodeName())

        if (prefix == null)
            return namespaces.get("xmlns")

        return namespaces.get("xmlns:" + prefix)
    }

    public static HashMap<String, String> getAllAttributes(org.w3c.dom.Node node) {
        HashMap<String, String> attributes = new HashMap<String, String>()
        NamedNodeMap attr = node.getAttributes()
        for (int j = 0; j < attr.getLength(); j++) {
            attributes.put(attr.item(j).getNodeName(), attr.item(j).getNodeValue())
        }
        return attributes
    }

    public static String getPrefix(String value) {
        try {
            return value.substring(0, value.indexOf(":"))
        } catch (Exception e) {
        }
        return null
    }

    /**
     * Document types for which this component does NOT require a receiver tax address
     * (DirRecep/CmnaRecep) to be populated before generation: Boletas (39/41) and Notas de
     * Crédito/Débito (56/61). The SII schema itself (DTE_v10.xsd) marks DirRecep/CmnaRecep
     * minOccurs="0" for all standard DTE types (only Liquidaciones, Ftdt-43, require them); this
     * list is stricter component policy for B2B/dispatch types (33/34/46/52). Single source of
     * truth shared between DteGenerationServices.get#ReceiverInfo (which populates the fields) and
     * generaFactura.groovy (which decides whether their absence is an error).
     */
    public static final List<String> DTE_TYPES_WITHOUT_RECEIVER_TAX_ADDRESS = ['Ftdt-39', 'Ftdt-41', 'Ftdt-56', 'Ftdt-61'].asImmutable()

    public static boolean requiresReceiverTaxAddress(String fiscalTaxDocumentTypeEnumId) {
        return !(fiscalTaxDocumentTypeEnumId in DTE_TYPES_WITHOUT_RECEIVER_TAX_ADDRESS)
    }

}
