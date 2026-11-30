import org.w3c.dom.Document

import org.moqui.entity.EntityValue
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition

import java.math.RoundingMode
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException

import cl.moit.dte.MoquiDTEUtils

import groovy.xml.MarkupBuilder

ExecutionContext ec = context.ec

// direccionReceptor/comunaReceptor are mandatory only for DTE types requiring a receiver tax
// address (see MoquiDTEUtils.requiresReceiverTaxAddress). Runs before any folio/CAF reservation
// or entity write so a rejection never burns a folio.
if (MoquiDTEUtils.requiresReceiverTaxAddress(fiscalTaxDocumentTypeEnumId)) {
    if (!direccionReceptor) {
        ec.message.addError("El campo direccionReceptor no puede estar vacio")
        return
    }
    if (!comunaReceptor) {
        ec.message.addError("El campo comunaReceptor no puede estar vacio")
        return
    }
}

// Convert generarXmlMontosBrutos boolean to indicadorMontosBrutos integer for XML generation
// Only set to 1 if true, otherwise leave as null (don't set 0)
indicadorMontosBrutos = generarXmlMontosBrutos ? 1 : null

dteConstituyeVentaTypeList = ['Ftdt-101', 'Ftdt-102', 'Ftdt-109', 'Ftdt-110', 'Ftdt-30', 'Ftdt-32', 'Ftdt-33', 'Ftdt-34', 'Ftdt-35', 'Ftdt-38', 'Ftdt-39', 'Ftdt-41']
// Una Guía de Despacho (Ftdt-52) constituye venta sólo con IndTraslado-1 (operación constituye venta)
// o IndTraslado-9 (venta para exportación); en otros traslados no documenta una venta.
guiaVentaIndTrasladoList = ['IndTraslado-1', 'IndTraslado-9']
guiaConstituyeVenta = fiscalTaxDocumentTypeEnumId == 'Ftdt-52' && indTrasladoEnumId in guiaVentaIndTrasladoList
EntityValue invoice = null
if (invoiceId) {
    invoice = ec.entity.find("mantle.account.invoice.Invoice").condition("invoiceId", invoiceId).forUpdate(true).one()
    if (invoice == null) {
        ec.message.addError("No se encuentra Invoice ${invoiceId}")
        return
    }
}
if (shipmentId) {
    EntityValue shipment = ec.entity.find("mantle.shipment.Shipment").condition("shipmentId", shipmentId).one()
    if (shipment == null) {
        ec.message.addError("No se encuentra Shipment ${shipmentId}")
        return
    }
}
if (invoiceId != null && (fiscalTaxDocumentTypeEnumId in dteConstituyeVentaTypeList || guiaConstituyeVenta)) {
    existingDteList = ec.entity.find("mchile.dte.FiscalTaxDocument").condition("invoiceId", invoiceId)
            .condition("fiscalTaxDocumentTypeEnumId", "in", dteConstituyeVentaTypeList + ['Ftdt-52']).list()
    // Descartar guías previas que no constituyen venta: sólo IndTraslado-1/9 documentan una venta.
    existingDteList = existingDteList.findAll { existingDte ->
        if (existingDte.fiscalTaxDocumentTypeEnumId != 'Ftdt-52') return true
        existingGuia = ec.entity.find("mchile.dte.GuiaDespacho").condition("fiscalTaxDocumentId", existingDte.fiscalTaxDocumentId).one()
        return existingGuia != null && existingGuia.indTrasladoEnumId in guiaVentaIndTrasladoList
    }
    if (existingDteList) {
        existingFiscalTaxDocumentTypeEnumId = existingDteList.first.fiscalTaxDocumentTypeEnumId
        dteEnum = ec.entity.find("moqui.basic.Enumeration").condition("enumId", existingFiscalTaxDocumentTypeEnumId).one()
        ec.message.addError("Ya existe un DTE para la orden de cobro ${invoiceId}, de tipo ${dteEnum.description} (${dteEnum.enumId})")
        return
    }
}

// load#DteConfig siempre retorna codigosActividadEconomica/direccionOrigen/comunaOrigen (desde
// PartyDteParams), pisando el valor entregado por el llamador; se preservan antes del putAll para
// que el valor del llamador (p.ej. la dirección de origen ingresada en "Nuevo Traslado") tenga
// prioridad sobre la dirección por defecto configurada del emisor.
codigosActividadEconomicaLlamador = codigosActividadEconomica
direccionOrigenLlamador = direccionOrigen
comunaOrigenLlamador = comunaOrigen

// Recuperacion de parametros de la organizacion -->
ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameter("partyId", issuerPartyId).call())

if (codigosActividadEconomicaLlamador)
    codigosActividadEconomica = codigosActividadEconomicaLlamador
if (direccionOrigenLlamador)
    direccionOrigen = direccionOrigenLlamador
if (comunaOrigenLlamador)
    comunaOrigen = comunaOrigenLlamador

// Get document storage base URL (includes tenant prefix when override is active)
storageUrlOut = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl").parameter("partyId", issuerPartyId).call()
storageBaseUrl = storageUrlOut.baseUrl

codigosActividadEconomicaList = codigosActividadEconomica ? codigosActividadEconomica.split(',')*.trim().findAll() : []
if (!codigosActividadEconomicaList) {
    ec.message.addError("Emisor no define códigos de Actividad Económica")
} else {
    // Esquema SII (DTE_v10.xsd): Acteco maxOccurs=4, entero positivo de máximo 6 dígitos
    if (codigosActividadEconomicaList.size() > 4)
        ec.message.addError("Máximo 4 códigos de Actividad Económica por DTE, se recibieron ${codigosActividadEconomicaList.size()} (${codigosActividadEconomica})")
    codigosActividadEconomicaList.each { codigo ->
        if (!(codigo ==~ /[0-9]{1,6}/) || codigo.toInteger() == 0)
            ec.message.addError("Código de Actividad Económica inválido: '${codigo}' (debe ser entero positivo de máximo 6 dígitos)")
    }
}

telefonosEmisor = [fonoContacto]

if (razonSocialOrganizacion == null || razonSocialOrganizacion.size() < 3) {
    ec.message.addError("Razón Social de emisor no puede tener menos de 3 caracteres")
}

// DirOrigen/CmnaOrigen are minOccurs="0" in DTE_v10.xsd, so a missing value passes XSD validation
// but SII rejects the envío after submission (HED-3-850/HED-3-851). Fail here instead of emitting
// a schema-valid DTE the SII is guaranteed to reject.
if (!direccionOrigen) {
    ec.message.addError("Emisor no define Dirección de Origen")
}
if (!comunaOrigen) {
    ec.message.addError("Emisor no define Comuna de Origen")
}

// SII RUTType (SiiTypes_v10.xsd): maxLength=10, pattern [0-9]+-([0-9]|K). The SAME type is used both
// inside the DTE body (RUTEmisor/RUTRecep) AND the EnvioDTE/EnvioBOLETA envelope (RutEmisor/RutEnvia/
// RutReceptor) -- but nothing validates it at generation time, so a RUT whose numeric part has more
// than 8 digits (ticket 108265: Boleta folio 58061/PAINE, receptor "143367500-9", 11 chars) can have
// a mathematically valid dígito verificador and sail through generation, only to fail later when the
// EnvioDte/EnvioBOLETA envelope is built for SII submission. Fail here instead. If SII changes
// RUTType's length/pattern in the future, update this check in the same change.
if (rutOrganizacion && !(rutOrganizacion.length() <= 10 && rutOrganizacion.toUpperCase() ==~ /[0-9]+-([0-9]|K)/))
    ec.message.addError("RUT de Emisor '${rutOrganizacion}' excede el formato SII (máximo 10 caracteres, ej. 12345678-9)")
if (rutReceptor && !(rutReceptor.length() <= 10 && rutReceptor.toUpperCase() ==~ /[0-9]+-([0-9]|K)/))
    ec.message.addError("RUT de Receptor '${rutReceptor}' excede el formato SII (máximo 10 caracteres, ej. 12345678-9)")

// codigosActividadEconomica/razonSocialOrganizacion/direccionOrigen/comunaOrigen/rutOrganizacion/
// rutReceptor checks above accumulate so multiple problems are reported together; stop here so a
// service call below never runs against ec.message in error state (Moqui skips the call and returns
// null, which would NPE on the result dereference).
if (ec.message.hasError()) return

vatTaxRate = ec.service.sync().name("mchile.TaxServices.get#VatTaxRate").parameter("date", new Timestamp(fechaEmision.time)).call().taxRate

// Giro Emisor - resolve#IssuerGiro inherits via PrtOrgRollup when issuerPartyId has no own giro
giroOutMap = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerGiro").parameter("partyId", issuerPartyId).call()
if (giroOutMap.giroId == null)
    ec.message.addError("No se encuentra giro primario para emisor ${issuerPartyId}")
if (giroOutMap.description == null || giroOutMap.description == '')
    ec.message.addError("No se encuentra descripción de giro primario para emisor ${issuerPartyId}")
giroEmisor = giroOutMap.description

// stop before service calls once validation has failed
if (ec.message.hasError()) return

// Recuperación del código SII de DTE -->
tipoDteMap = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode").parameters([fiscalTaxDocumentTypeEnumId:fiscalTaxDocumentTypeEnumId]).call()
tipoDte = tipoDteMap.siiCode
dteTypeDescription = tipoDteMap.dteTypeDescription

if (invoiceId) {
    referenciaTypeEnumId = "RefDteTypeFactura"
    if (invoice.otherPartyOrderId) {
        itemBillingList = ec.entity.find("mantle.order.OrderItemBilling").condition([invoiceId:invoiceId]).selectField("orderId,orderItemSeqId").list()
        if (itemBillingList) {
            orderList = ec.entity.find("mantle.order.OrderItemAndPart").condition([otherPartyOrderId:invoice.otherPartyOrderId, orderId:itemBillingList.orderId, orderId_op:"in", orderItemSeqId:itemBillingList.orderItemSeqId, orderItemSeqId_op:"in"]).orderBy("-otherPartyOrderDate").list()
            fecha = orderList.first?.otherPartyOrderDate?:ec.user.nowTimestamp
            orderId = orderList.first?.orderId
        } else
            fecha = ec.user.nowTimestamp
        reference = ec.entity.makeValue("mchile.dte.ReferenciaDte")
        reference.folio = invoice.otherPartyOrderId
        reference.razonReferencia = "Orden de Compra"
        reference.referenciaTypeEnumId = referenciaTypeEnumId
        reference.fecha = fecha
        reference.fiscalTaxDocumentTypeEnumId = "Ftdt-801"
        referenciaList.add(reference)
        if (orderId) {
            orderContentList = ec.entity.find("mantle.order.OrderContent").condition([orderId:orderId]).selectField("orderContentTypeEnumId,externalContentId,externalContentDate").list()
            if(orderContentList) {
                orderContentList.each {
                    if (!['Oct-801', 'Oct-Others'].contains(it.orderContentTypeEnumId)) {
                        referenceType = ec.entity.find("moqui.basic.Enumeration").condition([enumId:it.orderContentTypeEnumId]).one()
                        reference = ec.entity.makeValue("mchile.dte.ReferenciaDte")
                        reference.folio = it.externalContentId
                        reference.razonReferencia = referenceType.description
                        reference.referenciaTypeEnumId = referenciaTypeEnumId
                        reference.fecha = it.externalContentDate
                        reference.fiscalTaxDocumentTypeEnumId = referenceType.relatedEnumId
                        referenciaList.add(reference)
                    }
                }
            }
        }
    }
}

// formaPago / formaPagoEnumId / medioPago / terminoPago* / fechaVencimiento arrive already
// resolved (resolve#DtePaymentTerms) and are emitted as-is. Only the FchCancel date still needs
// to be derived here for the already-paid case, so it can feed <FchCancel>.
// Backfill formaPagoEnumId when a caller supplies only the numeric formaPago (e.g. guía path,
// hard-coded formaPago '2'): keep generate->persist parity via the ftd-forma-pago-enum mapper.
if (!formaPagoEnumId && formaPago)
    formaPagoEnumId = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#FormaPagoEnumIdFromFmaPago")
        .parameters([fmaPago: formaPago as String]).call()?.formaPagoEnumId
if (formaPagoEnumId == 'Ftdfp-Contado' && invoice != null && invoice.unpaidTotal == 0) {
    EntityCondition invoiceCondition = ec.entity.conditionFactory.makeCondition([ec.entity.conditionFactory.makeCondition("invoiceId", EntityCondition.EQUALS, invoiceId),
                        ec.entity.conditionFactory.makeCondition("toInvoiceId", EntityCondition.EQUALS, invoiceId)], EntityCondition.OR)
    EntityValue lastPaymentApplication = ec.entity.find("mantle.account.payment.PaymentApplication").condition(invoiceCondition).orderBy("-appliedDate").list().first
    fechaCancelacion = lastPaymentApplication?.appliedDate
    if (lastPaymentApplication?.appliedDate == null) {
        ec.message.addError("Invoice pagada, no se encuentra fecha de cancelación")
        return
    }
}

currencyUomId = 'CLP'
ec.logger.info("Creando DTE tipo ${tipoDte} (${dteTypeDescription})")
tasaIva = ec.l10n.format(vatTaxRate*100, "##")
if (tipoDte in ['33', '46', '43']) {
    Map<String, Object> detMap = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, draft ? "OrderItem" : "InvoiceItem", issuerPartyId, preciosIncluyenIva, generarXmlMontosBrutos, vatTaxRate)
    detalleList = detMap.detalleList
    totalNeto = detMap.totalNeto
    totalNetoRounded = detMap.totalNetoRounded
    totalBruto = detMap.totalBruto
    totalBrutoRounded = detMap.totalBrutoRounded
    totalIva = detMap.totalIva
    // Liquidación 43: comisiones afecto IVA is emitted separately in <Comisiones>/<ValComIVA>,
    // not in <Totales>/<IVA>. prepareDetails sums all ItemVatTax (including the IVA on
    // ItemExpCommissionFee) into totalIva, so subtract the comisiones afecto IVA here to
    // restore detail-only IVA. Mirrors what totalNetoRounded already represents.
    if (tipoDte == '43' && comisionesList && totalIva != null) {
        BigDecimal comisionesIva = (comisionesList.sum { (it.valorComisionIva ?: 0) as BigDecimal } ?: 0) as BigDecimal
        if (comisionesIva != 0) {
            totalIva = ((totalIva as BigDecimal) - comisionesIva)
        }
    }
    // Factura de Compra (Ftdt-46) and its NCs (Ftdt-61 referencing a Ftdt-46): under cambio de
    // sujeto the buyer retains the IVA. Per SII formula
    //     MntTotal = MntNeto + IVA + MntExe − Σ ImptoReten.MontoImp
    // the <IVA> element must still be emitted and equal to the retained amount; the matching
    // <ImptoReten> cancels it out, leaving MntTotal = MntNeto + MntExe (what the buyer pays).
    if (impuestoRetenido && tipoDte in ['46', '61']) {
        BigDecimal retencionTotal = (impuestoRetenido.sum { (it.monto ?: 0) as BigDecimal } ?: 0) as BigDecimal
        if (retencionTotal > 0) {
            totalIva = retencionTotal
            // The detail-derived totalIva was 0 (no ItemVatTax on retention invoices), so the
            // "received >= calculated" check would still pass; explicit skip protects callers that
            // pre-populate totalIva.
            skipIvaMismatchCalculation = true
            // SII HED-2-300: each AFECTO detail line must carry the per-line retention marker so the
            // detail-retention total reconciles with the header <ImptoReten>. Mark <Retenedor><IndAgente>R</IndAgente>
            // and <CodImpAdic>=header TipoImp (código 15 = IVA retenido total). Exento lines (IndExe set) are excluded.
            String codImpReten = impuestoRetenido[0]?.tipo
            detalleList.each { detalle ->
                if (!detalle.indicadorExento) {
                    detalle.retenedor = [indicadorAgente: 'R']
                    detalle.codigoImpuestoAdicional = [codImpReten]
                }
            }
        }
    }
    if (detMap.totalExento > 0) {
        totalExento = detMap.totalExento
        totalExentoRounded = detMap.totalExentoRounded
    }
    if (detMap.totalExentoClp > 0)
        totalExentoClp = detMap.totalExentoClp
    numberAfectos = detMap.numberAfectos
    numberExentos = detMap.numberExentos
    if (numberAfectos == 0 && numberExentos > 0 && tipoDte != '43') {
        ec.message.addMessage("Factura Electrónica solamente tiene ítemes exentos, cambiando tipo a Factura Electrónica Exenta")
        tipoDte = '34'
        fiscalTaxDocumentTypeEnumId = 'Ftdt-34'
        tasaIva = null
    }
    originalReferenciaList = referenciaList
    Map<String, Object> refMap = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, referenciaList, rutOrganizacion, tipoDte)
    referenciaList = refMap.referenciaList
    totalDescuentos = detMap.totalDescuentos
} else if (tipoDte in ['110', '111', '112']) {
    // DTE Exportación: Factura de Exportación Electrónica, Nota de Débito de Exportación Electrónica, Nota de Crédito de Exportación Electrónica
    Map<String, Object> detMap = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, draft ? "OrderItem" : "InvoiceItem", issuerPartyId, preciosIncluyenIva, generarXmlMontosBrutos, vatTaxRate)
    detalleList = detMap.detalleList
    totalExento = detMap.totalExento?:0
    totalExentoRounded = detMap.totalExentoRounded?:0
    if (detMap.totalNeto > 0)
        ec.message.addError("No se puede tener valor neto en factura de exportación")
    if (detMap.totalExentoClp > 0)
        totalExentoClp = detMap.totalExentoClp
    totalNeto = null
    numberAfectos = detMap.numberAfectos
    numberExentos = detMap.numberExentos
    originalReferenciaList = referenciaList
    Map<String, Object> refMap = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, referenciaList, rutOrganizacion, tipoDte)
    referenciaList = refMap.referenciaList
    totalDescuentos = detMap.totalDescuentos
    tasaIva = null
    // stop before service call once validation (totalNeto check above) has failed
    if (ec.message.hasError()) return
    ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#CurrencyUomMap").call())
    if (detMap.originCurrencyUomId) {
        currencyUomId = detMap.originCurrencyUomId
        tipoMoneda = uomToSiiCurrencyMap[detMap.originCurrencyUomId]
        // Build mandatory <OtraMoneda> block with CLP equivalents. TpoCambio is the CLP-per-foreign-unit
        // multiplier; derived from the parallel CLP totals prepareDetails accumulated for each item.
        BigDecimal foreignExento = (detMap.totalExento ?: 0) as BigDecimal
        BigDecimal clpExento = (detMap.totalExentoClp ?: 0) as BigDecimal
        if (foreignExento > 0 && clpExento > 0) {
            // TpoCambio admite decimales (p.ej. 914.46 CLP/USD); truncarlo a entero hace que los
            // montos en otra moneda no cuadren con MntExe × TpoCambio en la revisión del SII.
            BigDecimal tipoCambio = clpExento.divide(foreignExento, 2, RoundingMode.HALF_UP)
            if (totalesOtraMonedaMap == null) totalesOtraMonedaMap = [:]
            totalesOtraMonedaMap.codigo = 'PESO CL'
            totalesOtraMonedaMap.tipoCambio = tipoCambio
            // Exports have no IVA: MntExeOtrMnda == MntTotOtrMnda == sum(originAmount × tipoCambio).
            totalesOtraMonedaMap.montoExento = clpExento.setScale(0, RoundingMode.HALF_UP)
            totalesOtraMonedaMap.montoTotal = clpExento.setScale(0, RoundingMode.HALF_UP)
            // SII HED-1-803: forma de pago Sin Pago ⇒ montos en Otra Moneda deben ser cero.
            if (condicionesComercialesExportacionMap?.formaPagoExportacion == '21') {
                totalesOtraMonedaMap.montoExento = 0
                totalesOtraMonedaMap.montoTotal = 0
            }
        }
    }
    else
        tipoMoneda = uomToSiiCurrencyMap['CLP']
} else if (tipoDte == '34') {
    // Factura Exenta Electrónica
    Map<String, Object> detMap = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, draft? "OrderItem" : "InvoiceItem", issuerPartyId, preciosIncluyenIva, generarXmlMontosBrutos, vatTaxRate)
    detalleList = detMap.detalleList
    totalNeto = detMap.totalNeto
    totalNetoRounded = detMap.totalNetoRounded
    totalIva = detMap.totalIva
    totalExento = detMap.totalExento
    totalExentoRounded = detMap.totalExentoRounded
    numberAfectos = detMap.numberAfectos
    numberExentos = detMap.numberExentos
    if (numberAfectos > 0) {
        ec.message.addMessage("Factura Electrónica Exenta tiene ítemes afectos, cambiando tipo a Factura Electrónica")
        tipoDte = '33'
        fiscalTaxDocumentTypeEnumId = 'Ftdt-33'
        totalBruto = detMap.totalBruto
        totalBrutoRounded = detMap.totalBrutoRounded
    }
    originalReferenciaList = referenciaList
    Map<String, Object> refMap = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, referenciaList, rutOrganizacion, tipoDte)
    referenciaList = refMap.referenciaList
    totalDescuentos = detMap.totalDescuentos
    tasaIva = null
} else if (tipoDte == '61') {
    // Nota de Crédito Electrónica
    originalReferenciaList = referenciaList
    Map<String, Object> refMap = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, referenciaList, rutOrganizacion, tipoDte)
    referenciaList = refMap.referenciaList
    anulaBoleta = refMap.anulaBoleta
    folioAnulaBoleta = refMap.folioAnulaBoleta
    dteExenta = refMap.dteExenta
    if (referenciaList == null || referenciaList.size() == 0) {
        ec.message.addError("No se puede crear Nota de Crédito sin referencias")
        return
    }
    // Read codRef from the document reference, not the SET reference (TpoDocRef=SET, no codRef) which
    // sorts first for certification DTEs. Falls back to the first reference when there is no SET ref.
    codRef = (referenciaList.find { it.tipoDocumento != 'SET' } ?: referenciaList[0])?.codigo

    Map<String, Object> detMap = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, "InvoiceItem", codRef as Integer, issuerPartyId, preciosIncluyenIva, generarXmlMontosBrutos, vatTaxRate)
    detalleList = detMap.detalleList
    totalNeto = detMap.totalNeto
    totalNetoRounded = detMap.totalNetoRounded
    totalBruto = detMap.totalBruto
    totalBrutoRounded = detMap.totalBrutoRounded
    totalIva = detMap.totalIva
    totalExento = detMap.totalExento
    totalExentoRounded = detMap.totalExentoRounded

    if (codRef == "2" && detalleList.size() > 1) {
        ec.message.addError("codRef = 2 && detalleList.size() = ${detalleList.size()}")
        return
    }

    if (!codRef) {
        ec.message.addError("No se define Código de Referencia para Nota de Crédito")
        return
    }

    // Si la razon es modifica texto (2) no van los montos
    //ec.logger.warn("Codref: " + codRef + ", dteExenta: " + dteExenta)
    if (codRef == "2") {
        totalNeto = 0
        totalNetoRounded = 0
        totalExento = 0
        totalExentoRounded = 0
    }
    // Nota sobre documento exento (referencia Ftdt-34) sin contenido afecto propio: misma forma
    // que la factura exenta — sólo MntExe y MntTotal, sin TasaIVA ni MntNeto. Una nota con forma
    // afecta sobre un original exento es rechazada por el SII ("El Documento Original No Está
    // Correctamente Modificado" / "Los Valores del Encabezado No Cuadran"). El guard sobre
    // neto/IVA evita tocar notas con líneas afectas reales (dteExenta es heurístico).
    if (dteExenta && (totalNeto ?: 0) == 0 && (totalIva ?: 0) == 0) {
        tasaIva = null
        totalIva = null
        totalNeto = null
        totalNetoRounded = null
        if (totalExento == null) { totalExento = 0; totalExentoRounded = 0 }
    }
    // Factura de Compra (Ftdt-46) NC: buyer retains the IVA (cambio de sujeto). Mirror the 46 path —
    // set <IVA> to the retained amount so MntTotal = MntNeto + IVA − ImptoReten = MntNeto.
    if (impuestoRetenido && tipoDte == '61') {
        BigDecimal retencionTotal = (impuestoRetenido.sum { (it.monto ?: 0) as BigDecimal } ?: 0) as BigDecimal
        if (retencionTotal > 0) {
            totalIva = retencionTotal
            skipIvaMismatchCalculation = true
            // SII HED-2-300: same per-line retention marker as the Factura de Compra path so the NC's
            // detail-retention total reconciles with its header <ImptoReten>. Afecto lines only (skip IndExe).
            String codImpReten = impuestoRetenido[0]?.tipo
            detalleList.each { detalle ->
                if (!detalle.indicadorExento) {
                    detalle.retenedor = [indicadorAgente: 'R']
                    detalle.codigoImpuestoAdicional = [codImpReten]
                }
            }
        }
    }
    totalDescuentos = detMap.totalDescuentos
} else if (tipoDte == '56') {
    // Nota de Débito Electrónica
    originalReferenciaList = referenciaList
    Map<String, Object> refMap = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, referenciaList, rutOrganizacion, tipoDte)
    referenciaList = refMap.referenciaList
    dteExenta = refMap.dteExenta
    if (referenciaList == null || referenciaList.size() == 0) {
        ec.message.addError("No se puede crear Nota de Débito sin referencias")
        return
    }
    // Read codRef from the document reference, not the SET reference (TpoDocRef=SET, no codRef) which
    // sorts first for certification DTEs. Falls back to the first reference when there is no SET ref.
    codRef = (referenciaList.find { it.tipoDocumento != 'SET' } ?: referenciaList[0])?.codigo

    Map<String, Object> detMap = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, "DebitoItem", codRef as Integer, issuerPartyId, preciosIncluyenIva, generarXmlMontosBrutos, vatTaxRate)
    detalleList = detMap.detalleList
    totalNeto = detMap.totalNeto
    totalNetoRounded = detMap.totalNetoRounded
    totalBruto = detMap.totalBruto
    totalBrutoRounded = detMap.totalBrutoRounded
    totalIva = detMap.totalIva
    totalExento = detMap.totalExento
    totalExentoRounded = detMap.totalExentoRounded

    if (codRef == "2" && detalleList.size() > 1) {
        ec.message.addError("codRef = 2 && detalleList.size() = ${detalleList.size()}")
        return
    }

    if (codRef == "1") {
        // Ignore the SET reference (TpoDocRef=SET, certification set membership) — only the document
        // reference determines what an anula ND may reference (a Nota de Crédito).
        referenciaNoNC = referenciaList.find { it.tipoDocumento != '61' && it.tipoDocumento != 'SET' }
        if (referenciaNoNC) {
            ec.message.addError("Una Nota de Débito de Anulación solamente puede anular una Nota de Crédito")
            return
        }
    }

    // Si la razon es modifica texto (2) no van los montos
    if (codRef == "2") {
        totalNeto = 0
        totalNetoRounded = 0
        totalExento = 0
        totalExentoRounded = 0
    }
    // Nota de débito sobre documento exento (referencia Ftdt-34, o anula de una NC exenta) sin
    // contenido afecto propio: misma forma que la factura exenta — sólo MntExe y MntTotal, sin
    // TasaIVA ni MntNeto. El guard sobre neto/IVA evita tocar una ND afecta real: dteExenta es
    // heurístico (true para CUALQUIER ND que referencia una NC, ver prepareReferences).
    if (dteExenta && (totalNeto ?: 0) == 0 && (totalIva ?: 0) == 0) {
        tasaIva = null
        totalIva = null
        totalNeto = null
        totalNetoRounded = null
        if (totalExento == null) { totalExento = 0; totalExentoRounded = 0 }
    }
    // Factura de Compra (Ftdt-46) ND de anulación (Ftdt-56) que referencia una NC/FC con cambio de
    // sujeto: el comprador retiene el IVA. Espeja la ruta 46/61 — fijar <IVA> al monto retenido para
    // que MntTotal = MntNeto + IVA − ImptoReten = MntNeto (misma base neta que la NC anulada).
    if (impuestoRetenido && tipoDte == '56') {
        BigDecimal retencionTotal = (impuestoRetenido.sum { (it.monto ?: 0) as BigDecimal } ?: 0) as BigDecimal
        if (retencionTotal > 0) {
            totalIva = retencionTotal
            skipIvaMismatchCalculation = true
            // SII HED-2-300: marcador de retención por línea para que el total de retención del detalle
            // cuadre con el <ImptoReten> del header. Solo líneas afectas (omitir IndExe).
            String codImpReten = impuestoRetenido[0]?.tipo
            detalleList.each { detalle ->
                if (!detalle.indicadorExento) {
                    detalle.retenedor = [indicadorAgente: 'R']
                    detalle.codigoImpuestoAdicional = [codImpReten]
                }
            }
        }
    }
    totalDescuentos = detMap.totalDescuentos
} else if (tipoDte == '52') {
    // Guía de Despacho Electrónica
    ec.service.sync().name("mchile.sii.dte.DteInternalServices.validate#GuiaDespachoTraslado")
        .parameters([indTrasladoEnumId: indTrasladoEnumId, invoiceId: invoiceId]).call()
    // stop before service call once validate#GuiaDespachoTraslado has registered an error
    if (ec.message.hasError()) return
    indicadorTraslado = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode").parameters([fiscalTaxDocumentTypeEnumId: indTrasladoEnumId, enumTypeId: 'IndTraslado']).call().siiCode
    // TipoDespacho es opcional para traslado interno (IndTraslado-5): no hay despacho a un cliente,
    // y el SII rechaza la combinación con indicadores que no corresponden.
    if (tipoDespachoEnumId == null && indTrasladoEnumId != 'IndTraslado-5')
        ec.message.addError("No tipoDespachoEnumId for tipoDte 52 (Guía de Despacho)")
    if (tipoDespachoEnumId != null)
        tipoDespacho = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode").parameters([fiscalTaxDocumentTypeEnumId: tipoDespachoEnumId, enumTypeId: 'TipoDespacho']).call().siiCode

    // stop here once the missing-tipoDespachoEnumId check above has failed, so folio/CAF
    // reservation further down never runs against ec.message in error state
    if (ec.message.hasError()) return

    // TODO: Si la referencia es tipo fe de erratas, Monto Item puede ser 0
    originalReferenciaList = referenciaList
    Map<String, Object> refMap = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, referenciaList, rutOrganizacion, tipoDte)
    referenciaList = refMap.referenciaList
    dteExenta = refMap.dteExenta
    codRef = refMap.codigo

    Map<String, Object> detMap = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, fiscalTaxDocumentTypeEnumId, detailList, "ShipmentItem", codRef as Integer, issuerPartyId, preciosIncluyenIva, generarXmlMontosBrutos, vatTaxRate)
    detalleList = detMap.detalleList
    totalNeto = detMap.totalNeto
    totalNetoRounded = detMap.totalNetoRounded
    totalBruto = detMap.totalBruto
    totalBrutoRounded = detMap.totalBrutoRounded
    totalIva = detMap.totalIva
    totalExento = detMap.totalExento
    totalExentoRounded = detMap.totalExentoRounded
    totalDescuentos = detMap.totalDescuentos
} else {
    ec.message.addError("Cálculo de totales no implementado para tipo ${tipoDte}")
}

if (!detalleList) {
    ec.message.addError("El DTE debe incluir al menos un ítem de detalle; la lista de ítemes está vacía")
    return
}

//Obtención de folio y CAF -->
if (draft) {
    folio = "1"
    folioResult = [cafFragment:'<CAF version="1.0"> <DA> <RE>12345677-7</RE> <RS>CAF PARA USO DE PREVISUALIZACION</RS> <TD>33</TD> <RNG> <D>1324</D> <H>1503</H> </RNG> <FA>2021-11-10</FA> <RSAPK> <M>uX02i4mqmJ8hwWPwrRBJTBls5y3tylaSdXc9WQnkmUbnlHyGD2GH/zwSb5IYvOwGlChHtz0aKSITiPOiHTFfmw==</M> <E>Aw==</E> </RSAPK> <IDK>100</IDK> </DA> <FRMA algoritmo="SHA1withRSA">Fsh0/AFUH8dCcSgvXjiIT2wfO9QLYp94KNvGbeKc46jEMj2XgLxq7tBv83rVJ2bIgwytLoJCHaUOi4OnpkVjyg==</FRMA> </CAF>',
                   publicKey:''''-----BEGIN PUBLIC KEY-----
MFowDQYJKoZIhvcNAQEBBQADSQAwRgJBALl9NouJqpifIcFj8K0QSUwZbOct7cpW
knV3PVkJ5JlG55R8hQ9ih/88Em+SGLzsLJQoR7c9GikiE4jzoh0xX5sCAQM=
-----END PUBLIC KEY-----''',
                   privateKey:'''-----BEGIN RSA PRIVATE KEY-----
MIIBOgIBAAJBALl9NouJqpifIcFj8K0QSUwZbOct7cpWknV3PVkJ5JlG55R8hQ9i
h/88Em+SGLzsLJQoR7c9GikiE4jzoh0xX5sCAQMCQHuozwexHGW/a9ZCoHNgMN1m
SJoenobkYaOk05CxQxDYy64cThXXFJA5wsn/MTxMBUGpvx4fq3rJEB/6v3J8NXsC
IQDxJBA2u1nUvzOjBm+h79bC0fGGA0RcJ6xUyQnXAtuE5QIhAMTrQdkzRhRnscs6
I6zyo2HfuCMGyTzJSCaP8avum4p/AiEAoMK1edI74yoibK71Fp/kgeFLrqzYPW/I
OIYGj1c9A0MCIQCDR4E7d4QNmnaHfBfIocJBP9AXWdt924VvCqEdSb0G/wIhAJ+3
q4+htPABTvIWzZcF4LILEDnaZS791SWJYxbbE72D
-----END RSA PRIVATE KEY-----''']
} else {
    folioResult = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio").parameters([fiscalTaxDocumentTypeEnumId:fiscalTaxDocumentTypeEnumId, partyId:issuerPartyId]).call()
    folio = folioResult.folio
    if (folio == null)
        return
}

// SII certification SET reference: FolioRef must be the folio of the document carrying the
// reference (this DTE's own folio), not whatever placeholder the caller used before this
// DTE's folio was assigned.
referenciaList.each { referencia ->
    if (referencia.tipoDocumento == 'SET') referencia.folio = folio
}

// prepareReferences returns new maps, so the fix above never reaches originalReferenciaList,
// which is persisted verbatim to ReferenciaDte below ("Creación de referencias en BD"). Correct
// it too (SET = fiscalTaxDocumentTypeEnumId 'Ftdt-0' before prepareReferences, or tipoDocumento
// 'SET' if the caller already set it directly).
if (originalReferenciaList)
    originalReferenciaList.each { referencia ->
        if (referencia.fiscalTaxDocumentTypeEnumId == 'Ftdt-0' || referencia.tipoDocumento == 'SET') referencia.folio = folio
    }

descuentoORecargoGlobalList.each { dor ->
    if (dor.indicadorExento == null)
        descuentoORecargoAfecto = true
    else if (dor.indicadorExento == 1)
        descuentoORecargoAfecto = false
    else if (dor.indicadorExento == 2)
        return // No Facturable
    else
        ec.message.addError("indicadorExento en lista de descuento o recargo global debe tener valor nulo, 1 o 2")
    BigDecimal valor = null
    BigDecimal valorOrigin = null
    if (!(dor.tipoValor in ['%', '$']))
        ec.message.addError("tipoValor en descuento o recargo global debe ser '%' o '\$', recibido: ${dor.tipoValor}")
    if (dor.tipoValor == "%")
        esPorcentaje = true
    else
        esPorcentaje = false
    try {
        ec.logger.info("procesando descuento o recargo global: ${dor}")
        valor = dor.valor as BigDecimal
        valorOrigin = dor.montoOrigin as BigDecimal
    } catch (Exception e) {
        ec.message.addError("Valor inválido para recargo o descuento: ${dor.valor}")
    }
    // For fixed-amount (non-%) discounts/surcharges, `valor` is in the document/origin currency
    // (e.g. USD on a Factura de Exportación). The Clp-suffix accumulators must use `dor.monto`,
    // which is the pre-converted CLP equivalent. The non-Clp variants stay in origin currency via
    // `valorOrigin`. For percentage discounts (esPorcentaje), `valor` is a percent and `totalNeto`/
    // `totalExento` are in origin currency, so both sides use the same expression.
    BigDecimal montoClp = (dor.monto != null) ? (dor.monto as BigDecimal) : null
    if (dor.tipo == 'D') {
        if (descuentoORecargoAfecto)
            if (dor.montoOrigin != null) {
                descuentoGlobalAfecto = (descuentoGlobalAfecto?:0.0) + (esPorcentaje ? (valorOrigin * 0.01 * totalNeto) : valorOrigin)
                descuentoGlobalAfectoClp = (descuentoGlobalAfectoClp?:0.0) + (esPorcentaje ? (valor * 0.01 * totalNeto) : (montoClp ?: valor))
            } else {
                descuentoGlobalAfecto = (descuentoGlobalAfecto?:0.0) + (valor * (esPorcentaje ? (0.01 * totalNeto) : 1.0))
            }
        else
            if (dor.montoOrigin != null) {
                descuentoGlobalExento = (descuentoGlobalExento?:0.0) + (esPorcentaje ? (valorOrigin * 0.01 * totalExento) : valorOrigin)
                descuentoGlobalExentoClp = (descuentoGlobalExentoClp?:0.0) + (esPorcentaje ? (valor * 0.01 * totalExento) : (montoClp ?: valor))
            } else {
                descuentoGlobalExento = (descuentoGlobalExento?:0.0) + (valor * (esPorcentaje ? (0.01 * totalExento) : 1.0))
            }
    } else if (dor.tipo == 'R') {
        if (descuentoORecargoAfecto)
            if (dor.montoOrigin != null) {
                recargoGlobalAfecto = (recargoGlobalAfecto?:0.0) + (esPorcentaje ? (valorOrigin * 0.01 * totalNeto) : valorOrigin)
                recargoGlobalAfectoClp = (recargoGlobalAfectoClp?:0.0) + (esPorcentaje ? (valor * 0.01 * totalNeto) : (montoClp ?: valor))
            } else {
                recargoGlobalAfecto = (recargoGlobalAfecto?:0.0) + (valor * (esPorcentaje ? (0.01 * totalNeto) : 1.0))
            }
        else
            if (dor.montoOrigin != null) {
                recargoGlobalExento = (recargoGlobalExento?:0.0) + (esPorcentaje ? (valorOrigin * 0.01 * totalExento) : valorOrigin)
                recargoGlobalExentoClp = (recargoGlobalExentoClp?:0.0) + (esPorcentaje ? (valor * 0.01 * totalExento) : (montoClp ?: valor))
            } else {
                recargoGlobalExento = (recargoGlobalExento?:0.0) + (valor * (esPorcentaje ? (0.01 * totalExento) : 1.0))
            }
    } else {
        ec.message.addError("tipo en descuento o recargo global debe ser 'D' o 'R', recibido: ${dor.tipo}")
    }
}

// Exento global adjustment expressed with the SAME rounded value emitted in <DscRcgGlobal><ValorDR>
// (dor.valor). Using the emitted values here keeps MntExe/MntTotal reconciled with the detail:
//   MntExe = Σ(exento MontoItem) + Σ(exento recargo ValorDR) − Σ(exento descuento ValorDR)
BigDecimal ajusteExentoEmitido = 0.0
descuentoORecargoGlobalList.each { dorEmit ->
    if (dorEmit.indicadorExento == 1 && dorEmit.valor != null) {
        BigDecimal valorEmit = dorEmit.valor as BigDecimal
        if (dorEmit.tipo == 'R')
            ajusteExentoEmitido += valorEmit
        else if (dorEmit.tipo == 'D')
            ajusteExentoEmitido -= valorEmit
    }
}

// Totales
boolean afectoTotalsBranch = (totalNeto != null || descuentoGlobalAfecto != null || recargoGlobalAfecto != null)
if (afectoTotalsBranch) {
    totalNeto = (totalNeto?:0.0) - (descuentoGlobalAfecto?:0.0) + (recargoGlobalAfecto?:0.0)
    totalNetoRounded = (totalNetoRounded?:0.0) - (descuentoGlobalAfecto?:0.0) + (recargoGlobalAfecto?:0.0)
    // Also adjust totalBrutoRounded for global discounts/charges when in gross mode
    if (generarXmlMontosBrutos && totalBrutoRounded != null) {
        if (preciosIncluyenIva)
            totalBrutoRounded = (totalBrutoRounded?:0.0) - (descuentoGlobalAfecto?:0.0) + (recargoGlobalAfecto?:0.0)
        else
            totalBrutoRounded = (totalBrutoRounded?:0.0) - ((descuentoGlobalAfecto?:0.0)*(1+vatTaxRate)).setScale(0, RoundingMode.HALF_UP)
                                                        + ((recargoGlobalAfecto?:0.0)*(1+vatTaxRate)).setScale(0, RoundingMode.HALF_UP)
    }
    // Adjust totalExento and totalExentoRounded for global discounts/charges on exempt amounts
    if (totalExento != null) {
        totalExento = (totalExento?:0.0) - (descuentoGlobalExento?:0.0) + (recargoGlobalExento?:0.0)
        totalExentoRounded = (totalExentoRounded?:0.0) - (descuentoGlobalExento?:0.0) + (recargoGlobalExento?:0.0)
    }
    montoIVARecuperable = totalIva
} else {
    // For export DTEs with foreign currency invoices (totalExentoClp set), <Totales>/<MntTotal>
    // must be in the document currency (USD), not CLP. The CLP equivalent goes in <OtraMoneda>.
    // For non-export exempt DTEs (Ftdt-34/41 in CLP), totalExento and totalExentoClp are
    // identical so the choice doesn't matter.
    boolean isExportForeignCurrency = (tipoDte in ['110', '111', '112'] && totalExentoClp != null)
    if (isExportForeignCurrency)
        totalInvoice = (totalExentoRounded?:0.0) + ajusteExentoEmitido
    else if (totalExentoClp != null)
        totalInvoice = (totalExentoClp?:0.0) - (descuentoGlobalExentoClp?:0.0) + (recargoGlobalExentoClp?:0.0)
    else
        totalInvoice = (totalExentoRounded?:0.0) + ajusteExentoEmitido
    ec.logger.info("Calculando totalInvoice para exento (totalExento ${totalExento}): ${totalInvoice}")
    // SII: forma de pago Sin Pago ⇒ MntTotal = 0 (el compare de totales usa totalExentoClp, no totalInvoice).
    if (tipoDte in ['110', '111', '112'] && condicionesComercialesExportacionMap?.formaPagoExportacion == '21')
        totalInvoice = 0
}

// Pure-exento path (no afecto/neto): the afecto branch above never adjusts MntExe, so apply the
// exento global discounts/charges here too. Use the SAME emitted <ValorDR> values so MntExe
// reconciles with the detail (SII HED-2-220) and, for an export, equals MntTotal (both derive
// from totalExentoRounded + ajusteExentoEmitido).
if (!afectoTotalsBranch && totalExento != null && ajusteExentoEmitido != 0) {
    totalExento = (totalExento?:0.0) - (descuentoGlobalExento?:0.0) + (recargoGlobalExento?:0.0)
    totalExentoRounded = (totalExentoRounded?:0.0) + ajusteExentoEmitido
}

if (totalExento != null)
    // HALF_UP, no truncar: en moneda extranjera el residuo decimal de recargos globales (p.ej.
    // 30259.51) debe redondear a 30260 — `as Integer` trunca y el encabezado no cuadra ante el SII.
    totalExento = ((ec.l10n.roundCurrency(totalExento, currencyUomId)) as BigDecimal).setScale(0, RoundingMode.HALF_UP).intValue()
if (totalNetoRounded != null)
    totalNetoRounded = ec.l10n.roundCurrency(totalNetoRounded, currencyUomId) as Integer
if (totalBrutoRounded != null)
    totalBrutoRounded = ec.l10n.roundCurrency(totalBrutoRounded, currencyUomId) as Integer
if (totalIva != null)
    totalIva = ec.l10n.roundCurrency(totalIva, currencyUomId) as Integer

// For both gross and net XML formats: calculate IVA from rounded net amount using HALF_UP rounding
// This ensures consistent IVA calculation regardless of XML format
if (generarXmlMontosBrutos) {
    // Gross XML mode: use totalNetoRounded for calculation
    calculatedIva = (((totalNetoRounded ?: 0.0) as BigDecimal) * ((vatTaxRate ?: 0.0) as BigDecimal)).setScale(0, RoundingMode.HALF_UP)
} else {
    // Net XML mode: use totalNetoRounded for calculation (consistent with gross mode)
    calculatedIva = (((totalNetoRounded ?: 0.0) as BigDecimal) * ((vatTaxRate ?: 0.0) as BigDecimal)).setScale(0, RoundingMode.HALF_UP)
}

if (totalIva == null) {
    // Skip default-to-calculatedIva for export DTEs (no IVA) and Ftdt-46/61 under full retention
    // (IVA is reported separately in <ImptoReten>, not in <Totales>/<IVA>).
    boolean retentionMode = (impuestoRetenido && tipoDte in ['46', '61', '56'])
    if (!(tipoDte in ['110', '111', '112']) && !retentionMode)
        totalIva = calculatedIva
} else if (tipoDte == '43') {
    // Liquidación: the header <IVA> must equal round(MntNeto × tasa) per SII (MntNeto = totalNetoRounded).
    // Building it as (Σ detail IVA − Σ round(comisiónIva)) is rounding-lossy: subtracting per-comisión
    // rounded IVA from the aggregate-rounded total can drift ±1 peso from the net-derived value, which the
    // downstream check then rejects. Emit the exact net-derived IVA instead. A divergence beyond rounding
    // noise still signals a real data problem, so surface that as a warning (not a hard block).
    BigDecimal ivaDrift = ((totalIva as BigDecimal) - (calculatedIva as BigDecimal)).abs()
    if (ivaDrift > ((detalleList?.size() ?: 0) + (comisionesList?.size() ?: 0) + 1))
        ec.message.addMessage("IVA de detalles (${totalIva}) difiere del calculado (${calculatedIva}) más allá del redondeo en liquidación ${invoiceId}", "warning")
    totalIva = calculatedIva
} else if (!skipIvaMismatchCalculation && (totalIva - calculatedIva) > 0) {
    ec.message.addError("Error en Iva, recibido de detalles: ${totalIva}, calculado: ${calculatedIva}")
}

// Gross mode post-hoc adjustment: if rounding causes MontoItem sum to differ from
// invoice.invoiceTotal, adjust the largest MontoItem. This handles both import-originated
// items (where ajusteDecimal is skipped in gross conversion) and EECA-originated items
// (where half-peso net prices may round differently in gross).
if (generarXmlMontosBrutos && invoice) {
    BigDecimal expectedTotal = invoice.invoiceTotal.setScale(0, RoundingMode.HALF_UP)
    BigDecimal computedGross = ((totalBrutoRounded?:0) as BigDecimal) + ((totalExento?:0) as BigDecimal) - ((descuentoGlobalExento?:0) as BigDecimal) + ((recargoGlobalExento?:0) as BigDecimal)
    BigDecimal diff = expectedTotal - computedGross.setScale(0, RoundingMode.HALF_UP)
    if (diff != 0 && diff.abs() <= detalleList.size()) {
        def largestDetalle = detalleList.findAll { it.montoItem != null }.max { it.montoItem }
        if (largestDetalle) {
            largestDetalle.montoItem = (largestDetalle.montoItem as BigDecimal) + diff
            totalBrutoRounded = (totalBrutoRounded as BigDecimal) + diff
            ec.logger.info("Adjusted gross MontoItem by ${diff} peso(s) for round-trip rounding consistency")
        }
    }
}

// Calculate totalInvoice after IVA is finalized
if (totalNeto != null || descuentoGlobalAfecto != null || recargoGlobalAfecto != null) {
    if (generarXmlMontosBrutos) {
        // GROSS mode: MntTotal = sum of GROSS MontoItems (what customer pays)
        // Then derive MntNeto and IVA backwards from MntTotal
        totalInvoice = (totalBrutoRounded?:0.0) + (totalExento?:0.0) - (descuentoGlobalExento?:0.0) + (recargoGlobalExento?:0.0)

        BigDecimal afectoTotal = (totalInvoice - (totalExento?:0.0) + (descuentoGlobalExento?:0.0) - (recargoGlobalExento?:0.0)) as BigDecimal

        // Find MntNeto, IVA such that MntNeto + IVA = afectoTotal and IVA ≈ round(MntNeto × vatRate)
        if (afectoTotal > 0 && vatTaxRate > 0) {
            BigDecimal candidateNet = afectoTotal.divide(BigDecimal.ONE + vatTaxRate, 0, RoundingMode.HALF_UP)
            BigDecimal candidateIva = (candidateNet * vatTaxRate).setScale(0, RoundingMode.HALF_UP)

            // Search within ±10 pesos to find exact match (wider range for multi-item documents)
            if (candidateNet + candidateIva != afectoTotal) {
                boolean found = false
                for (int delta = -10; delta <= 10 && !found; delta++) {
                    BigDecimal tryNet = candidateNet + delta
                    BigDecimal tryIva = (tryNet * vatTaxRate).setScale(0, RoundingMode.HALF_UP)
                    if (tryNet + tryIva == afectoTotal) {
                        candidateNet = tryNet
                        candidateIva = tryIva
                        found = true
                    }
                }
                if (!found) {
                    // No exact solution exists - use closest approximation where IVA is correctly rounded
                    ec.logger.warn("No exact MntNeto + IVA = MntTotal solution found for afectoTotal=${afectoTotal}. Using MntNeto=${candidateNet}, IVA=${candidateIva}, sum=${candidateNet + candidateIva}")
                }
            }

            if (candidateNet != totalNetoRounded)
                ec.logger.info("Ajustando MntNeto de ${totalNetoRounded} a ${candidateNet} para GROSS mode (MntTotal=${afectoTotal})")
            totalNetoRounded = candidateNet
            totalIva = candidateIva
        }
    } else {
        // Net XML: MntTotal = MntNeto (rounded sum of MontoItems) + IVA + MntExe
        // Use totalNetoRounded (sum of individually rounded MontoItems) to match XML MntNeto
        totalInvoice = (totalNetoRounded?:0.0) + (totalIva?:0.0) + (totalExentoRounded?:0.0) - (descuentoGlobalExento?:0.0) + (recargoGlobalExento?:0.0)
    }
}

// Liquidación 43: fórmula MntTotal = MntNeto + MntExe + IVA − (ValComNeto + ValComExe +
// ValComIVA), PERO el validador de envío sólo la aplica si <Totales> lleva el bloque
// <Comisiones> con esos totales (DTE_v10.xsd: Totales/Comisiones antes de MntTotal). Sin él,
// computa parciales = Neto+Exe+IVA y restar produce RPR HED-2-260 (envío 253687296); con el
// MntTotal sin restar, la revisión del set rechaza el encabezado (envíos 253686604/253687526).
// Emitir ambos: los totales de comisiones en <Totales> y el MntTotal descontado.
BigDecimal comisionesAporte = 0
if (tipoDte == '43' && comisionesList) {
    // El SII calcula el IVA de comisiones sobre la base neta AGREGADA; la suma de IVAs
    // redondeados por línea puede diferir en ±1 (caso 4996530-3: 140+376=516 vs
    // round(2713×0.19)=515 → "Valores del Encabezado No Cuadran"). Ajustar la línea de mayor
    // IVA para que la suma por línea coincida con el agregado.
    BigDecimal comIvaAggregate = (((comisionesList.sum { (it.valorComisionNeto ?: 0) as BigDecimal } ?: 0) as BigDecimal) * vatTaxRate).setScale(0, RoundingMode.HALF_UP)
    BigDecimal comIvaPerLineSum = (comisionesList.sum { (it.valorComisionIva ?: 0) as BigDecimal } ?: 0) as BigDecimal
    BigDecimal comIvaDiff = comIvaAggregate - comIvaPerLineSum
    if (comIvaDiff != 0) {
        def comIvaTarget = comisionesList.findAll { it.valorComisionIva != null }.max { (it.valorComisionIva as BigDecimal).abs() }
        if (comIvaTarget != null) {
            comIvaTarget.valorComisionIva = (comIvaTarget.valorComisionIva as BigDecimal) + comIvaDiff
            ec.logger.info("Liquidación: ValComIVA ajustado en ${comIvaDiff} peso(s) para cuadrar con el IVA agregado de comisiones")
        }
    }
    comisionesAporte = (comisionesList.sum {
        ((it.valorComisionNeto ?: 0) as BigDecimal) + ((it.valorComisionIva ?: 0) as BigDecimal) + ((it.valorComisionExento ?: 0) as BigDecimal)
    } ?: 0) as BigDecimal
    totalesComisiones = [
        valorNeto: ((comisionesList.sum { (it.valorComisionNeto ?: 0) as BigDecimal } ?: 0) as BigDecimal),
        valorExento: ((comisionesList.sum { (it.valorComisionExento ?: 0) as BigDecimal } ?: 0) as BigDecimal),
        valorIva: ((comisionesList.sum { (it.valorComisionIva ?: 0) as BigDecimal } ?: 0) as BigDecimal)]
}

// Factura de Compra (Ftdt-46) and NCs that reference one: per SII formula
//     MntTotal = MntNeto + IVA + MntExe − Σ ImptoReten.MontoImp
// the retention is subtracted from MntTotal. Because we set totalIva = retentionTotal above,
// the net effect leaves totalInvoice at MntNeto + MntExe (the buyer's payable).
if (impuestoRetenido && tipoDte in ['46', '61', '56'] && totalInvoice != null) {
    BigDecimal retencionTotal = (impuestoRetenido.sum { (it.monto ?: 0) as BigDecimal } ?: 0) as BigDecimal
    if (retencionTotal != 0) {
        totalInvoice = (totalInvoice as BigDecimal) - retencionTotal
    }
}

// Chequeo de valores entre Invoice y calculados
if (invoice) {
    // For export DTEs in foreign currency, totalInvoice is the foreign-currency MntTotal but
    // invoice.invoiceTotal is in CLP. Compare against the CLP equivalent we accumulated instead.
    // For Liquidación 43 the invoice grand total includes the comisiones (excluded from the emitted
    // MntTotal per SII HED-2-260), so add them back here to reconcile against invoice.invoiceTotal.
    BigDecimal totalInvoiceForCompare = (totalInvoice as BigDecimal) + comisionesAporte
    if (tipoDte in ['110', '111', '112'] && totalExentoClp != null) {
        totalInvoiceForCompare = ((totalExentoClp ?: 0) as BigDecimal) - ((descuentoGlobalExentoClp ?: 0) as BigDecimal) + ((recargoGlobalExentoClp ?: 0) as BigDecimal)
    }
    // Liquidación 43 splits IVA into the header <IVA> (round(MntNeto×tasa)) and per-comisión <ValComIVA>
    // (round(comisiónNet×tasa)), whereas the invoice computes IVA on the COMBINED afecto base — so
    // round(A)+Σround(bⱼ) can differ from round(A+Σbⱼ) by a rounding peso per comisión. The emitted DTE
    // stays internally consistent (MntTotal = MntNeto+IVA+MntExe); only this bookkeeping cross-check drifts.
    // Tolerate that rounding for 43; a larger gap still signals a real error (missing item, wrong amount).
    BigDecimal totalDrift = (invoice.invoiceTotal.setScale(0, RoundingMode.HALF_UP) - totalInvoiceForCompare.setScale(0, RoundingMode.HALF_UP)).abs()
    BigDecimal totalTolerance = (tipoDte == '43') ? (((comisionesList?.size() ?: 0) + 1) as BigDecimal) : (0 as BigDecimal)
    if (totalDrift > totalTolerance) {
        ec.message.addError("No coinciden valores totales de DTE, calculado: ${ec.l10n.formatCurrency(totalInvoiceForCompare, invoice.currencyUomId)}, en invoice ${invoiceId}: ${ec.l10n.formatCurrency(invoice.invoiceTotal, invoice.currencyUomId)}")
    }
}

// Liquidación 43 con comisiones: descontar del MntTotal (ver fórmula arriba; requiere que
// <Totales> lleve el bloque <Comisiones> — emitido vía totalesComisiones).
if (tipoDte == '43' && comisionesAporte != 0 && totalInvoice != null)
    totalInvoice = (totalInvoice as BigDecimal) - comisionesAporte

totalInvoice = ((ec.l10n.roundCurrency(totalInvoice, currencyUomId)) as BigDecimal).setScale(0, RoundingMode.HALF_UP).intValue()

idDocumento = "Dte-" + ec.l10n.format(ec.user.nowTimestamp, "yyyyMMddHHmmssSSS")
String tmstFirmaResp = ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss")

if (giroReceptor == null && fiscalTaxDocumentTypeEnumId in ['Ftdt-33','Ftdt-34','Ftdt-52','Ftdt-43', 'Ftdt-46'])
    ec.message.addError("No se define giro y es obligatorio para tipo de DTE ${fiscalTaxDocumentTypeEnumId}")

if (giroReceptor && giroReceptor.length() > 39)
    giroReceptor = giroReceptor.substring(0,39)
razonSocialReceptorTimbre = razonSocialReceptor && razonSocialReceptor.length() > 39? razonSocialReceptor.substring(0,39): razonSocialReceptor

StringWriter xmlWriter = new StringWriter()
MarkupBuilder xmlBuilder = new MarkupBuilder(new IndentPrinter(new PrintWriter(xmlWriter), "", false))

// Timbre
String detalleIt1 = detalleList.get(0).nombreItem
if (detalleIt1.length() > 40)
    detalleIt1 = detalleIt1.substring(0, 40)

xmlBuilder.DD() {
    RE(rutOrganizacion)
    TD(tipoDte)
    F(folio)
    FE(ec.l10n.format(fechaEmision, "yyyy-MM-dd"))
    RR(rutReceptor)
    RSR(razonSocialReceptorTimbre)
    MNT(totalInvoice)
    IT1(detalleIt1)
    xmlBuilder.getMkp().yieldUnescaped(folioResult.cafFragment.replaceAll('>\\s*<', '><').trim())
    TSTED(ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss"))
}
datosTed = xmlWriter.toString()
xmlWriter.close()

if (forceIva) {
    diff = forceIva - (totalIva ?: 0)
    totalIva = forceIva
    totalInvoice += diff
}

xmlWriter = new StringWriter()
xmlBuilder = new MarkupBuilder(xmlWriter)
xmlBuilder.printer.incrementIndent()
xmlBuilder.printer.incrementIndent()
xmlBuilder.Encabezado() {
    IdDoc {
        TipoDTE(tipoDte)
        Folio(folio)
        FchEmis(ec.l10n.format(fechaEmision, "yyyy-MM-dd"))
        if (indicacionNoRebaja)
            IndNoRebaja(indicacionNoRebaja)
        if (tipoDespacho)
            TipoDespacho(tipoDespacho)
        if (tipoDte == '52')
            IndTraslado(indicadorTraslado)
        if (tipoImpresion)
            TpoImpresion(tipoImpresion)
        if (indicadorServicio)
            IndServicio(indicadorServicio)
        if (indicadorMontosBrutos)
            MntBruto(indicadorMontosBrutos)
        if (tipoTransaccionComprador)
            TpoTranCompra(tipoTransaccionCompra)
        if (tipoTransaccionVendedor)
            TpoTranVenta(tipoTransaccionVendedor)
        if (formaPago)
            FmaPago(formaPago)
        if (condicionesComercialesExportacionMap?.formaPagoExportacion)
            FmaPagExp(condicionesComercialesExportacionMap?.formaPagoExportacion)
        if (fechaCancelacion)
            FchCancel(ec.l10n.format(fechaCancelacion, 'yyyy-MM-dd'))
        if (montoCancelacion)
            MntCancel(montoCancelacion)
        if (saldoInsoluto)
            SaldoInsol(saldoInsoluto)
        pagosList.each { pago ->
            MntPagos {
                FchPago(ec.l10n.format(pago.fechaPago, 'yyyy-MM-dd'))
                MntPago(pago.monto)
                if (pago.glosa)
                    GlosaPagos(pago.glosa)
            }
        }
        if (periodoDesde)
            PeriodoDesde(ec.l10n.format(periodoDesde, 'yyyy-MM-dd'))
        if (periodoHasta)
            PeriodoHasta(ec.l10n.format(periodoHasta, 'yyyy-MM-dd'))
        if (medioPago)
            MedioPago(medioPago)
        if (tipoCuentaPago)
            TpoCtaPago(tipoCuentaPago)
        if (numeroCuentaPago)
            NumCtaPago(numeroCuentaPago)
        if (bancoPago)
            BcoPago(bancoPago)
        if (terminoPagoCodigo)
            TermPagoCdg(terminoPagoCodigo)
        if (terminoPagoGlosa)
            TermPagoGlosa(terminoPagoGlosa)
        if (terminoPagoDias)
            TermPagoDias(terminoPagoDias)
        if (fechaVencimiento)
            FchVenc(ec.l10n.format(fechaVencimiento, "yyyy-MM-dd"))
        if (tipoFacturaEspecial)
            TipoFactEsp(tipoFacturaEspecial)
    }
    Emisor {
        RUTEmisor(rutOrganizacion)
        RznSoc(razonSocialOrganizacion)
        GiroEmis(giroEmisor)
        telefonosEmisor.each { telefono ->
            if (telefono)
                Telefono(telefono)
        }
        if (mailContacto)
            CorreoEmisor(mailContacto)
        codigosActividadEconomicaList.each { codigoActividad ->
            Acteco(codigoActividad)
        }
        if (guiaExportacionMap)
            GuiaExport {
                if (guiaExportacionMap.codigoTraslado)
                    CdgTraslado(guiaExportacionMap.codigoTraslado)
                if (guiaExportacionMap.folioAutorizacion)
                    FolioAut(guiaExportacionMap.folioAutorizacion)
                if (guiaExportacionMap.fechaAutorizacion)
                    FchAut(l10n.format(guiaExportacionMap.fechaAutorizacion, 'yyyy-MM-dd'))
            }
        if (sucursal)
            Sucursal(sucursal)
        if (codigoSucursalSii)
            CdgSIISucur(codigoSucursalSii)
        if (codigoAdicionalSucursal)
            CdgAdicSucur(codigoAdicionalSucursal)
        if (direccionOrigen)
            DirOrigen(direccionOrigen)
        if (comunaOrigen)
            CmnaOrigen(comunaOrigen)
        if (ciudadOrigen)
            CiudadOrigen(ciudadOrigen)
        if (codigoVendedor)
            CdgVendedor(codigoVendedor)
        if (identificadorAdicionalEmisor)
            IdAdicEmisor(identificadorAdicionalEmisor)
    }
    if (rutMandante)
        RUTMandante(rutMandante)
    Receptor {
        RUTRecep(rutReceptor)
        if (codigoInternoReceptor)
            CdgIntRecep(codigoInternoReceptor)
        RznSocRecep(razonSocialReceptor)
        if (receptorExtranjero)
            Extranjero{
                if (receptorExtranjero.idValue)
                    NumId(receptorExtranjero.idValue)
                // Nacionalidad = código SII del país receptor (del set/aduana), no el countryGeoId del party
                // receptor. En certificación el receptor es fijo (Panamá) pero el set indica el país destino
                // (Venezuela/Alemania); además <Nacionalidad> espera el código SII, no un geoId. Debe ser
                // consistente con <CodPaisRecep>.
                if (aduanaMap?.codigoPaisReceptor || receptorExtranjero.nacionalidad)
                    Nacionalidad(aduanaMap?.codigoPaisReceptor ?: receptorExtranjero.nacionalidad)
                if (receptorExtranjero.tipoDocumento)
                    TipoDocID(receptorExtranjero.tipoDocumento)
                if (receptorExtranjero.idAdicional)
                    IdAdicRecep(receptorExtranjero.idAdicional)
            }
        if (giroReceptor && giroReceptor.replaceAll('\s', '') != '')
            GiroRecep(giroReceptor)
        if (contactoReceptor)
            Contacto(contactoReceptor)
        if (correoReceptor)
            CorreoRecep(correoReceptor)
        if (direccionReceptor)
            DirRecep(direccionReceptor)
        if (comunaReceptor)
            CmnaRecep(comunaReceptor)
        if (ciudadReceptor)
            CiudadRecep(ciudadReceptor)
        if (direccionPostalReceptor)
            DirPostal(direccionPostalReceptor)
        if (comunaPostalReceptor)
            CmnaPostal(comunaPostalReceptor)
        if (ciudadPostalReceptor)
            CiudadPostal(ciudadPostalReceptor)
    }
    if (rutSolicitante)
        RUTSolicita(rutSolicitante)
    if (transporteMap || aduanaMap)
        Transporte{
            if (transporteMap) {
                // Truncate to the DTE_v10.xsd max lengths (Patente/PatenteCarro 8, NombreChofer 30,
                // DirDest 70, CmnaDest/CiudadDest 20), same precedent as nombreItem/uom elsewhere in
                // this file.
                if (transporteMap.patente)
                    Patente(transporteMap.patente.toString().length() > 8 ? transporteMap.patente.toString().substring(0, 8) : transporteMap.patente)
                if (transporteMap.patenteCarro)
                    PatenteCarro(transporteMap.patenteCarro.toString().length() > 8 ? transporteMap.patenteCarro.toString().substring(0, 8) : transporteMap.patenteCarro)
                if (transporteMap.rutTransportista)
                    RUTTrans(transporteMap.rutTransportista)
                // RUTChofer and NombreChofer are both required by DTE_v10.xsd when Chofer is present —
                // never emit a half-populated Chofer.
                if (transporteMap.rutChofer && transporteMap.nombreChofer)
                    Chofer {
                        RUTChofer(transporteMap.rutChofer)
                        NombreChofer(transporteMap.nombreChofer.toString().length() > 30 ? transporteMap.nombreChofer.toString().substring(0, 30) : transporteMap.nombreChofer)
                    }
                if (transporteMap.direccionDestino)
                    DirDest(transporteMap.direccionDestino.toString().length() > 70 ? transporteMap.direccionDestino.toString().substring(0, 70) : transporteMap.direccionDestino)
                if (transporteMap.comunaDestino)
                    CmnaDest(transporteMap.comunaDestino.toString().length() > 20 ? transporteMap.comunaDestino.toString().substring(0, 20) : transporteMap.comunaDestino)
                if (transporteMap.ciudadDestino)
                    CiudadDest(transporteMap.ciudadDestino.toString().length() > 20 ? transporteMap.ciudadDestino.toString().substring(0, 20) : transporteMap.ciudadDestino)
            }
            if (aduanaMap)
                Aduana {
                    if (aduanaMap.codigoModalidadVenta)
                        CodModVenta(aduanaMap.codigoModalidadVenta)
                    if (aduanaMap.codigoClausulaVenta)
                        CodClauVenta(aduanaMap.codigoClausulaVenta)
                    if (aduanaMap.totalClausulaVenta)
                        TotClauVenta(aduanaMap.totalClausulaVenta)
                    if (aduanaMap.codigoViaTransporte)
                        CodViaTransp(aduanaMap.codigoViaTransporte)
                    if (aduanaMap.nombreMedioTransporte)
                        NombreTransp(aduanaMap.nombreMedioTransporte)
                    if (aduanaMap.rutCompaniaTransporte)
                        RUTCiaTransp(aduanaMap.rutCompaniaTransporte)
                    if (aduanaMap.nombreCompaniaTransporte)
                        NomCiaTransp(aduanaMap.nombreCompaniaTransporte)
                    if (aduanaMap.idAdicionalCompaniaTransporte)
                        IdAdicTransp(aduanaMap.idAdicionalCompaniaTransporte)
                    if (aduanaMap.booking)
                        Booking(aduanaMap.booking)
                    if (aduanaMap.operador)
                        Operador(aduanaMap.operador)
                    if (aduanaMap.codigoPuertoEmbarque)
                        CodPtoEmbarque(aduanaMap.codigoPuertoEmbarque)
                    if (aduanaMap.idAdicionalPuertoEmbarque)
                        IdAdicPtoEmb(aduanaMap.idAdicionalPuertoEmbarque)
                    if (aduanaMap.codigoPuertoDesembarque)
                        CodPtoDesemb(aduanaMap.codigoPuertoDesembarque)
                    if (aduanaMap.idAdicionalPuertoDesembarque)
                        IdAdicPtoDesemb(aduanaMap.idAdicionalPuertoDesembarque)
                    if (aduanaMap.tara)
                        Tara(aduanaMap.tara)
                    if (aduanaMap.unidadMedidaTara)
                        CodUnidMedTara(aduanaMap.unidadMedidaTara)
                    if (aduanaMap.pesoBruto)
                        PesoBruto(aduanaMap.pesoBruto)
                    if (aduanaMap.unidadMedidaPesoBruto)
                        CodUnidPesoBruto(aduanaMap.unidadMedidaPesoBruto)
                    if (aduanaMap.pesoNeto)
                        PesoNeto(aduanaMap.pesoNeto)
                    if (aduanaMap.unidadMedidaPesoNeto)
                        CodUnidPesoNeto(aduanaMap.unidadMedidaPesoNeto)
                    if (aduanaMap.totalItems)
                        TotItems(aduanaMap.totalItems)
                    if (aduanaMap.totalBultos)
                        TotBultos(aduanaMap.totalBultos)
                    // El mapeo genérico de términos entrega aduanaTipoBultos como UN Map (un solo tipo
                    // de bulto); normalizar a lista. CantBultos cae al TotBultos del documento cuando
                    // no viene término propio (set de certificación: un tipo de bulto, TOTAL BULTOS).
                    def tipoBultosEmitList = (aduanaTipoBultos instanceof Map) ? [aduanaTipoBultos] : (aduanaTipoBultos ?: [])
                    tipoBultosEmitList.each { tipoBulto ->
                        TipoBultos {
                            if (tipoBulto.codigoTipo)
                                CodTpoBultos(tipoBulto.codigoTipo)
                            if (tipoBulto.cantidadBultos || aduanaMap.totalBultos)
                                CantBultos(tipoBulto.cantidadBultos ?: aduanaMap.totalBultos)
                            if (tipoBulto.marcas)
                                Marcas(tipoBulto.marcas)
                            if (tipoBulto.idContainer)
                                IdContainer(tipoBulto.idContainer)
                            if (tipoBulto.sello)
                                Sello(tipoBulto.sello)
                            if (tipoBulto.emisorSello)
                                EmisorSello(tipoBulto.emisorSello)
                        }
                    }
                    if (aduanaMap.montoFlete)
                        MntFlete(aduanaMap.montoFlete)
                    if (aduanaMap.montoSeguro)
                        MntSeguro(aduanaMap.montoSeguro)
                    if (aduanaMap.codigoPaisReceptor)
                        CodPaisRecep(aduanaMap.codigoPaisReceptor)
                    if (aduanaMap.codigoPaisDestino)
                        CodPaisDestin(aduanaMap.codigoPaisDestino)
                }
            // FchSalida/HraSalida/FchLlegada (Res. Ex. N 154) are siblings of Transporte/Aduana per
            // DTE_v10.xsd, not nested inside Aduana. Caller pre-formats as AAAA-MM-DD / HH:MI:SS.
            if (transporteMap) {
                if (transporteMap.fchSalida)
                    FchSalida(transporteMap.fchSalida)
                if (transporteMap.hraSalida)
                    HraSalida(transporteMap.hraSalida)
                if (transporteMap.fchLlegada)
                    FchLlegada(transporteMap.fchLlegada)
            }
        }
    Totales {
        if (tipoMoneda)
            TpoMoneda(tipoMoneda)
        if (totalNetoRounded != null)
            MntNeto(totalNetoRounded)
        if (totalExentoRounded != null)
            MntExe(((totalExentoRounded as BigDecimal).setScale(0, java.math.RoundingMode.HALF_UP)).intValue())
        if (montoBase)
            MntBase(montoBase)
        if (montoMargenComercializacion)
            MntMargenCom(montoMargenComercializacion)
        if (tasaIva)
            TasaIVA(tasaIva)
        if (totalIva)
            IVA(totalIva as Integer)
        if (ivaPropio)
            IVAProp(ivaPropio)
        if (ivaTerceros)
            IVATerc(ivaTerceros)
        impuestoRetenido.each { impRet ->
            ImptoReten{
                TipoImp(impRet.tipo)
                if (impRet.tasa)
                    TasaImp(impRet.tasa)
                MontoImp(impRet.monto)
            }
        }
        if (ivaNoRetenido)
            IVANoRet(ivaNoRetenido)
        if (creditoEmpresasConstructoras)
            CredEC(creditoEmpresasConstructoras)
        if (garantiaEnvases)
            GrntDep(garantiaEnvases)
        if (totalesComisiones)
            Comisiones {
                if (totalesComisiones.valorNeto)
                    ValComNeto(totalesComisiones.valorNeto)
                if (totalesComisiones.valorExento)
                    ValComExe(totalesComisiones.valorExento)
                if (totalesComisiones.valorIva)
                    ValComIVA(totalesComisiones.valorIva)
            }
        MntTotal(totalInvoice)
        if (montoNoFacturable)
            MontoNF(montoNoFacturable)
        if (montoPeriodo)
            MontoPeriodo(montoPeriodo)
        if (saldoAnterior)
            SaldoAnterior(saldoAnterior)
        if (valorPagar)
            VlrPagar(valorPagar)
    }
    if (totalesOtraMonedaMap)
        OtraMoneda{
            TpoMoneda(totalesOtraMonedaMap.codigo)
            if (totalesOtraMonedaMap.tipoCambio)
                TpoCambio(totalesOtraMonedaMap.tipoCambio)
            if (totalesOtraMonedaMap.montoNeto)
                MntNetoOtrMnda(totalesOtraMonedaMap.montoNeto)
            if (totalesOtraMonedaMap.montoExento)
                MntExeOtrMnda(totalesOtraMonedaMap.montoExento)
            if (totalesOtraMonedaMap.montoFaenamientoCarne)
                MntFaeCarneOtrMnda(totalesOtraMonedaMap.montoFaenamientoCarne)
            if (totalesOtraMonedaMap.margenComercializacion)
                MntMargComOtrMnda(totalesOtraMonedaMap.margenComercializacion)
            if (totalesOtraMonedaMap.iva)
                IVAOtrMnda(totalesOtraMonedaMap.iva)
            totalesOtraMonedaMap.impuestosRentenciones.each { ret ->
                ImpRetOtrMnda {
                    TipoImpOtrMnda(ret.tipo)
                    if (ret.tasa)
                        TasaImpOtrMnda(ret.tasa)
                    VlrImpOtrMnda(ret.valor)
                }
            }
            if (totalesOtraMonedaMap.ivaNoRetenido)
                IVANoRetOtrMnda(totalesOtraMonedaMap.ivaNoRetenido)
            MntTotOtrMnda(totalesOtraMonedaMap.montoTotal)
        }
}
xmlEncabezado = xmlWriter.toString()
xmlWriter.close()

if (detalleList) {
    xmlWriter = new StringWriter()
    xmlBuilder = new MarkupBuilder(xmlWriter)
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.DetallesContainer {
        detalleList.each { detalle ->
            Detalle {
                NroLinDet(detalle.numeroLinea)
                detalle.codigoItem.each { codigoItem ->
                    CdgItem {
                        TpoCodigo(codigoItem.tipoCodigo)
                        VlrCodigo(codigoItem.valorCodigo)
                    }
                }
                if (detalle.tipoDocumentoLiquidacion)
                    TpoDocLiq(detalle.tipoDocumentoLiquidacion)
                if (detalle.indicadorExento)
                    IndExe(detalle.indicadorExento)
                if (detalle.retenedor)
                    Retenedor {
                        IndAgente(detalle.retenedor.indicadorAgente)
                        if (detalle.retenedor.montoBase)
                            MntBaseFaena(detalle.retenedor.montoBase)
                        if (detalle.retenedor.montoMargenComercializacion)
                            MntMargComer(detalle.retenedor.montoMargenComercializacion)
                        if (detalle.retenedor.precioUnitarioConsumidorFinal)
                            PrcConsFinal(detalle.retenedor.precioUnitarioConsumidorFinal)
                    }
                NmbItem(detalle.nombreItem)
                if (detalle.descripcionItem)
                    DscItem(detalle.descripcionItem)
                if (detalle.cantidadUnidadReferencia)
                    QtyRef(detalle.cantidadUnidadReferencia)
                if (detalle.unidadMedidaReferencia)
                    UnmdRef(detalle.unidadMedidaReferencia)
                if (detalle.precioUnidadReferencia)
                    PrcRef(detalle.precioUnidadReferencia)
                // Per SII, MontoItem must equal QtyItem × PrcItem (signs included). For Liquidación 43
                // grouped lines we emit QtyItem = cantidadDocumentosLiquidados and adjust PrcItem to
                // (MontoItem / QtyItem) per-doc average so the SII validator's product check passes.
                // Default to 1 when the upstream item has no quantity — SII treats missing QtyItem as 0
                // and rejects the line with "Valor Detalle Distinto a Precio * Cantidad".
                def emitQtyItem = (tipoDte == '43') ? detalle.cantidadDocumentosLiquidados : (detalle.quantity ?: 1)
                // Una línea de nota sin valor (sin precio y con MontoItem 0) — p.ej. una NC "corrige texto/giro"
                // o una ND que anula una nota de ese tipo — no tiene nada que cuadrar. Emitir QtyItem sin PrcItem
                // dispara la validación del SII MontoItem = QtyItem × PrcItem ("Los Valores de la Línea N del
                // Detalle No Cuadran"). Se omite QtyItem para que la línea lleve sólo NmbItem + MontoItem=0.
                boolean zeroValueNoteLine = tipoDte in ['56', '61'] &&
                        (detalle.priceItem == null || detalle.priceItem == 0 || detalle.priceItem == "0") &&
                        (detalle.montoItem == null || (detalle.montoItem as BigDecimal) == 0)
                if (!zeroValueNoteLine)
                    QtyItem(emitQtyItem)
                detalle.subcantidad.each { subcant ->
                    SubCantidad {
                        SubQty(subcant.quantity)
                        SubCod(subcant.codigo)
                        if (subcant.tipoCodigo)
                            TipCodSubQty(subcant.tipoCodigo)
                    }
                }
                if (detalle.fechaElaboracion)
                    FchElabor(detalle.fechaElaboracion)
                if (detalle.fechaVencimiento)
                    FchVencim(detalle.fechaVencimiento)
                if (detalle.uom)
                    UnmdItem(detalle.uom)
                if (detalle.priceItem != null && detalle.priceItem != 0 && detalle.priceItem != "0") {
                    // Liquidación 43: las líneas agrupan documentos (cantidad + total de línea); un precio
                    // unitario es un dato que el set no especifica y la revisión SII rechaza cada línea que
                    // lo lleva ("Los Valores de la Línea N del Detalle No Cuadran") — nunca emitir PrcItem.
                    // Para otros tipos, emitir priceItem tal cual.
                    if (tipoDte != '43')
                        PrcItem((detalle.priceItem as BigDecimal).setScale(6, java.math.RoundingMode.FLOOR))
                }
                if (detalle.otraMoneda)
                    OtrMnda {
                        PrcOtrMon(detalle.otraMoneda.precio)
                        Moneda(detalle.otraMoneda.moneda)
                        if (detalle.otraMoneda.factorConversion)
                            FctConv(detalle.otraMoneda.factorConversion)
                        if (detalle.otraMoneda.descuento)
                            DctoOtrMnda(detalle.otraMoneda.descuento)
                        if (detalle.otraMoneda.recargo)
                            RecargoOtrMnda(detalle.otraMoneda.recargo)
                        MontoItemOtrMnda(detalle.otraMoneda.monto)
                    }
                if (detalle.porcentajeDescuento)
                    DescuentoPct(detalle.porcentajeDescuento)
                if (detalle.montoDescuento)
                    DescuentoMonto(detalle.montoDescuento.setScale(0, java.math.RoundingMode.HALF_UP))
                detalle.subDescuento.each { sd ->
                    SubDscto {
                        TipoDscto(sd.tipo)
                        ValorDscto(sd.valor)
                    }
                }
                if (detalle.recargoPorcentaje)
                    RecargoPct(detalle.recargoPorcentaje)
                if (detalle.recargoMonto)
                    RecargoMonto(detalle.recargoMonto)
                detalle.subRecargo.each { sr ->
                    SubRecargo {
                        TipoRecargo(sr.tipo)
                        ValorRecargo(sr.valor)
                    }
                }
                detalle.codigoImpuestoAdicional.each { codigoImpuestoAdicional ->
                    CodImpAdic(codigoImpuestoAdicional)
                }
                // Liquidación 43: SII sums the detail MontoItems and compares against MntNeto/MntExe
                // (HED-2-220). A netted Nota de Crédito line (TpoDocLiq=60, negative TOTAL LINEA) must
                // therefore emit a NEGATIVE MontoItem so Σ(MontoItem) matches the netted totals. Keep
                // the signed value (do NOT abs); PrcItem carries the matching sign so the SII product
                // check MontoItem == QtyItem × PrcItem still holds.
                BigDecimal montoItemToEmit = (detalle.montoItem as BigDecimal).setScale(0, java.math.RoundingMode.HALF_UP)
                MontoItem(montoItemToEmit)
            }
        }
    }
    xmlDetalles = xmlWriter.toString().replaceFirst("\\s*<DetallesContainer>", "").replaceFirst("\\s*</DetallesContainer>", "")
    xmlWriter.close()
} else
    detalles = ""

if (subTotales) {
    xmlWriter = new StringWriter()
    xmlBuilder = new MarkupBuilder(xmlWriter)
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.SubtotalesContainer {
        subTototales.each {
            SubTotInfo { subTot ->
                NroSTI(subTot.seqNum)
                GlosaSTI(subTot.glosa)
                if (subTot.orden)
                    OrdenSTI(subTot.orden)
                if (subTot.valorNeto)
                    SubTotNetoSTI(subTot.valorNeto)
                if (subTot.valorIva)
                    SubTotIVASTI(subTot.valorIva)
                if (subTot.impustosAdicionales)
                    SubTotAdicSTI(subTot.impustosAdicionales)
                if (subTot.valorExento)
                    SubTotExeSTI(subTot.valorExento)
                if (subTot.total)
                    ValSubtotSTI(subTot.total)
                subTot.numeroLineasDetalle.each { nroLinDet ->
                    LineasDeta(nroLinDet)
                }
            }
        }
    }
    xmlSubTotales = xmlWriter.toString().replaceFirst("\\s*<SubtotalesContainer>", "").replaceFirst("\\s*</SubtotalesContainer>", "")
    xmlWriter.close()
} else
    xmlSubTotales = ""

if (descuentoORecargoGlobalList) {
    xmlWriter = new StringWriter()
    xmlBuilder = new MarkupBuilder(xmlWriter)
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.DescuentoORecargoGlobalContainer {
        descuentoORecargoGlobalList.each { discountOrChargeMap ->
            DscRcgGlobal{
                NroLinDR(discountOrChargeMap.numeroLinea)
                TpoMov(discountOrChargeMap.tipo)
                GlosaDR(discountOrChargeMap.glosa)
                TpoValor(discountOrChargeMap.tipoValor)
                ValorDR(discountOrChargeMap.valor)
                if (discountOrChargeMap.valorOtraMoneda)
                    ValorDROtrMnda(discountOrChargeMap.valorOtraMoneda)
                if (discountOrChargeMap.indicadorExento)
                    IndExeDR(discountOrChargeMap.indicadorExento)
            }
        }
    }
    xmlDescuentosORecargosGlobales = xmlWriter.toString().replaceFirst("\\s*<DescuentoORecargoGlobalContainer>", "").replaceFirst("\\s*</DescuentoORecargoGlobalContainer>", "")
    xmlWriter.close()
} else
    xmlDescuentosORecargosGlobales = ""

if (referenciaList) {
    xmlWriter = new StringWriter()
    xmlBuilder = new MarkupBuilder(xmlWriter)
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.ReferenciasContainer {
        referenciaList.each { referencia ->
            Referencia {
                NroLinRef(referencia.numeroLinea)
                TpoDocRef(referencia.tipoDocumento)
                if (referencia.indicadorGlobal)
                    IndGlobal('1')
                FolioRef(referencia.folio)
                if (referencia.rutOtro)
                    RUTOtr(referencia.rutOtro)
                if (referencia.fecha)
                    FchRef(ec.l10n.format(referencia.fecha, "yyyy-MM-dd"))
                if (referencia.codigo)
                    CodRef(referencia.codigo)
                if (referencia.razon)
                    RazonRef(referencia.razon)
            }
        }
    }
    xmlReferencias = xmlWriter.toString().replaceFirst("\\s*<ReferenciasContainer>", "").replaceFirst("\\s*</ReferenciasContainer>", "")
    xmlWriter.close()
} else
    xmlReferencias = ""

if (comisionesList) {
    xmlWriter = new StringWriter()
    xmlBuilder = new MarkupBuilder(xmlWriter)
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.printer.incrementIndent()
    xmlBuilder.ComisionesContainer {
        comisionesList.each { comision ->
            Comisiones {
                NroLinCom(comision.seqNum)
                TipoMovim(comision.tipoMovimiento)
                Glosa(comision.glosa)
                if (comision.tasa)
                    TasaComision(comision.tasa)
                // Per DTE_v10.xsd, both ValComNeto and ValComExe are required (no minOccurs="0")
                // for per-line Comisiones; ValComIVA is optional. Default missing sides to 0.
                ValComNeto(comision.valorComisionNeto ?: 0)
                ValComExe(comision.valorComisionExento ?: 0)
                if (comision.valorComisionIva)
                    ValComIVA(comision.valorComisionIva)
            }
        }
    }
    xmlComisiones = xmlWriter.toString().replaceFirst("\\s*<ComisionesContainer>", "").replaceFirst("\\s*</ComisionesContainer>", "")
    xmlWriter.close()
} else
    xmlComisiones = ""

xmlWriter = new StringWriter()
xmlBuilder = new MarkupBuilder(xmlWriter)

String schemaLocation = 'http://www.sii.cl/SiiDte DTE_v10.xsd'
if (rutReceptor == '61603000-0') {
    // Fonasa no soporta recibir el schemaLocation dentro del XML de intercambio (Envío DTE)
    dteAttributesMap = [xmlns: 'http://www.sii.cl/SiiDte', version: '1.0']
} else
    dteAttributesMap = [xmlns: 'http://www.sii.cl/SiiDte', 'xmlns:xsi': 'http://www.w3.org/2001/XMLSchema-instance', version: '1.0', 'xsi:schemaLocation': schemaLocation]

if (tipoDte in ['33', '34', '46', '52', '56', '61']) {
    descripcionTipo = "${tipoDte}"
    signingTag = "Documento"
    notAllowedFieldList = ['codigoAdicionalSucursal', 'tipoMoneda', 'receptorExtranjero.idAdicional']
    requiredFieldList = []
    if (tipoDte == '52') {
        descripcionTipo = "Guía de Despacho"
        requiredFieldList = ['indicadorTraslado']
    }
    notAllowedFieldListDetalle = ['tipoDocumentoLiquidacion']
    notAllowedFieldListDetalleSubcantidad = ['tipoCodigo']
} else if (tipoDte in ['110', '111', '112']) {
    descripcionTipo = "Facturas de Exportación"
    notAllowedFieldList = ['tipoDespacho', 'tipoImpresion', 'indicadorMontosBrutos', 'tipoTransaccionComprador', 'tipoTransaccionVendedor', 'tipoFacturaEspecial', 'rutMandante',
                           'rutSolicitante', 'totalNeto', 'montoBase', 'montoMargenComercializacion', 'tasaIva', 'totalIva', 'ivaPropio', 'ivaTerceros', 'impuestoRetenido',
                           'ivaNoRetenido', 'creditoEmpresasConstructoras', 'garantiaEnvases', 'comisionesList', 'montoNoFacturable', 'montoPeriodo', 'saldoAnterior', 'valorPagar',
                           'totalesOtraMonedaMap.montoNeto', 'totalesOtraMonedaMap.montoFaenamientoCarne', 'totalesOtraMonedaMap.margenComercializacion', 'totalesOtraMonedaMap.iva', 'totalesOtraMonedaMap.impuestosRentenciones',
                           'totalesOtraMonedaMap.ivaNoRetenido', 'receptorExtranjero.tipoDocumento']
    notAllowedFieldListDetalle = ['retenedor', 'codigoImpuestoAdicional', 'tipoDocumentoLiquidacion']
    requiredFieldList = ['tipoMoneda']
    signingTag = "Exportaciones"
} else if (tipoDte in ['43']) {
    notAllowedFieldList = ['indicacionNoRebaja', 'tipoDespacho', 'tipoImpresion', 'condicionesComercialesExportacionMap', 'tipoFacturaEspecial', 'guiaExportacionMap', 'codigoAdicionalSucursal',
                           'identificadorAdicionalEmisor', 'rutMandante', 'rutSolicitante', 'transporteMap', 'aduanaMap', 'tipoMoneda', 'montoBase', 'montoMargenComercializacion',
                           'ivaNoRetenido', 'creditoEmpresasConstructoras', 'garantiaEnvases', 'montoNoFacturable', 'totalesOtraMonedaMap', 'receptorExtranjero.tipoDocumento']
    notAllowedFieldListDetalle = ['retenedor', 'otraMoneda', 'porcentajeDescuento', 'montoDescuento', 'subDescuento', 'recargoPorcentaje', 'recargoMonto', 'subRecargo']
    notAllowedFieldListReferencia = ['rutOtro']
    notAllowedFieldListDetalleSubcantidad = ['tipoCodigo']
    signingTag = "Liquidacion"
} else {
    ec.message.addError("Unable to generate DTE of type ${tipoDte}")
}
notAllowedFieldList.each { fieldName ->
    if (ec.context[fieldName] != null)
        ec.message.addError("${descripcionTipo} no puede tener campo ${fieldName}")
}
requiredFieldList.each { fieldName ->
    if (ec.context[fieldName] == null)
        ec.message.addError("${descripcionTipo} debe tener campo ${fieldName}")
}
detalleList.each { detalle ->
    notAllowedFieldListDetalle.each { fieldName ->
        if (detalle[fieldName != null])
            ec.message.addError("${descripcionTipo} debe tener campo ${fieldName} en detalles")
    }
    detalle.subcantidad.each { subcantidad ->
        notAllowedFieldListDetalleSubcantidad.each { fieldName ->
            if (subcantidad[fieldName != null])
                ec.message.addError("${descripcionTipo} debe tener campo ${fieldName} en detalles.subcantidad")
        }
    }
}
referenciaList.each { referencia ->
    notAllowedFieldListReferencia.each { fieldName ->
        if (referencia[fieldName != null])
            ec.message.addError("${descripcionTipo} debe tener campo ${fieldName} en referencia")
    }
}
notAllowedFieldListDetalle

// Fail loudly rather than send a malformed FolioRef to SII: a null/empty folio on any reference
// is always invalid. A literal "0" is also invalid, except we exempt IndGlobal=1 references
// (referencing a set of documents) as a precaution — the DTE_v10.xsd annotation for IndGlobal
// does not itself state what FolioRef should be in that case.
referenciaList.eachWithIndex { referencia, idx ->
    String folioRefStr = referencia.folio == null ? null : referencia.folio.toString().trim()
    if (!folioRefStr || (folioRefStr == "0" && !referencia.indicadorGlobal))
        ec.message.addError("Referencia inválida (índice ${idx}, TpoDocRef=${referencia.tipoDocumento}): FolioRef no puede ser nulo, vacío o '0'")
}

if (ec.message.hasError())
    return

xmlBuilder.DTE(dteAttributesMap) {
    if (tipoDte in ['33', '34', '46', '52', '56', '61'])
        Documento(ID: idDocumento) {
            xmlBuilder.getMkp().yieldUnescaped(xmlEncabezado)
            xmlBuilder.getMkp().yieldUnescaped(xmlDetalles)
            xmlBuilder.getMkp().yieldUnescaped(xmlSubTotales)
            xmlBuilder.getMkp().yieldUnescaped(xmlDescuentosORecargosGlobales)
            xmlBuilder.getMkp().yieldUnescaped(xmlReferencias)
            xmlBuilder.getMkp().yieldUnescaped(xmlComisiones)
            TED (version:"1.0") {
                xmlBuilder.getMkp().yieldUnescaped(datosTed)
                FRMT(algoritmo:"SHA1withRSA", MoquiDTEUtils.firmaTimbre(datosTed, folioResult.privateKey))
            }
            TmstFirma(ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss"))
        }
    else if (tipoDte in ['110', '111', '112'])
        Exportaciones(ID: idDocumento) {
            xmlBuilder.getMkp().yieldUnescaped(xmlEncabezado)
            xmlBuilder.getMkp().yieldUnescaped(xmlDetalles)
            xmlBuilder.getMkp().yieldUnescaped(xmlSubTotales)
            xmlBuilder.getMkp().yieldUnescaped(xmlDescuentosORecargosGlobales)
            xmlBuilder.getMkp().yieldUnescaped(xmlReferencias)
            TED (version:"1.0") {
                xmlBuilder.getMkp().yieldUnescaped(datosTed)
                FRMT(algoritmo:"SHA1withRSA", MoquiDTEUtils.firmaTimbre(datosTed, folioResult.privateKey))
            }
            TmstFirma(ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss"))
        }
    else if (tipoDte == '43')
        Liquidacion(ID: idDocumento) {
            xmlBuilder.getMkp().yieldUnescaped(xmlEncabezado)
            xmlBuilder.getMkp().yieldUnescaped(xmlDetalles)
            xmlBuilder.getMkp().yieldUnescaped(xmlSubTotales)
            xmlBuilder.getMkp().yieldUnescaped(xmlReferencias)
            xmlBuilder.getMkp().yieldUnescaped(xmlComisiones)
            TED (version:"1.0") {
                xmlBuilder.getMkp().yieldUnescaped(datosTed)
                FRMT(algoritmo:"SHA1withRSA", MoquiDTEUtils.firmaTimbre(datosTed, folioResult.privateKey))
            }
            TmstFirma(ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss"))
        }
}

uri = "#" + idDocumento

String facturaXmlString = xmlWriter.toString()
facturaXmlString = facturaXmlString.replaceAll("[^\\x00-\\xFF]", "")
xmlWriter.close()

Document doc2 = MoquiDTEUtils.parseDocument(facturaXmlString.getBytes())
if (certificate == null) {
    ec.message.addError("No se pudo resolver el certificado de firma para el emisor ${issuerPartyId}. Revise la configuración del certificado (propio o heredado vía useCertificateFromPartyId).")
    return
}
try {
    certificate.checkValidity()
} catch (CertificateExpiredException e) {
    ec.message.addError("Certificado expirado, no se puede emitir DTE")
} catch (CertificateNotYetValidException e) {
    ec.message.addError("Certificado aún no válido, no se puede emitir DTE")
}
if (ec.message.hasError()) return
byte[] facturaXml = MoquiDTEUtils.sign(doc2, uri, pkey, certificate, uri, signingTag)

try {
    MoquiDTEUtils.validateDocumentSii(ec, facturaXml, schemaLocation)
} catch (Exception e) {
    ec.logger.error("Failed generated DTE validation", e)
    ec.logger.warn("XML:\n${facturaXmlString}")
    ec.message.addError("Failed generated DTE validation: ${e.message}")
}

doc2 = MoquiDTEUtils.parseDocument(facturaXml)
if (!MoquiDTEUtils.verifySignature(doc2, "/sii:DTE/sii:${signingTag}", "/sii:DTE/sii:${signingTag}/sii:TmstFirma/text()")) {
    ec.message.addError("Error al generar DTE tipo ${tipoDte} (${dteTypeDescription}) folio ${folio}: firma inválida")
}

if (ec.message.hasError()) {
    ec.logger.info(facturaXmlString);
    return
}
ec.logger.info(facturaXmlString);

ec.logger.info("DTE tipo ${tipoDte} (${dteTypeDescription}) folio ${folio} generada OK")

if (!draft) {
    // Creación de registro en FiscalTaxDocument -->
    dteEv = ec.entity.find("mchile.dte.FiscalTaxDocument").condition([fiscalTaxDocumentTypeEnumId:fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber:folio, issuerPartyId:issuerPartyId]).one()

    dteEv.receiverPartyId = receiverPartyId
    dteEv.receiverPartyIdTypeEnumId = "PtidNationalTaxId"
    dteEv.receiverPartyIdValue = rutReceptor.trim()
    dteEv.statusId = "Ftd-Issued"
    dteEv.issuedByUserId = ec.user.userId
    dteEv.sentAuthStatusId = "Ftd-NotSentAuth"
    // Self-issued DTE (SII certification): receiver === issuer, no external delivery needed
    dteEv.sentRecStatusId = (rutReceptor?.trim() == rutOrganizacion) ? "Ftd-ReceiverAck" : "Ftd-NotSentRec"
    dteEv.invoiceId = invoiceId
    dteEv.shipmentId = shipmentId
    Timestamp ts = new Timestamp(fechaEmision.time)
    dteEv.date = ts
    dteEv.formaPagoEnumId = formaPagoEnumId
    dteEv.update()

    if (tipoDte == '52') {
        ec.service.sync().name("store#mchile.dte.GuiaDespacho").parameters([fiscalTaxDocumentId:dteEv.fiscalTaxDocumentId, indTrasladoEnumId:indTrasladoEnumId]).call()
    }

    xmlContentLocation = "${storageBaseUrl}/dte/${rutOrganizacion}/DTE-${tipoDte}-${folio}.xml"
    pdfContentLocation = "${storageBaseUrl}/dte/${rutOrganizacion}/DTE-${tipoDte}-${folio}.pdf"

    // Creacion de registros en FiscalTaxDocumentContent
    createMapBase = [fiscalTaxDocumentId:dteEv.fiscalTaxDocumentId, contentDte:ts]
    ec.context.putAll(ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentContent").parameters(createMapBase+[fiscalTaxDocumentContentTypeEnumId:'Ftdct-Xml', contentLocation:xmlContentLocation]).call())
} else {
    xmlContentFile = File.createTempFile("draftDteXml", "pdf")
    xmlContentLocation = xmlContentFile.getAbsolutePath()
}

if (ec.message.hasError()) return

ec.resource.getLocationReference(xmlContentLocation).putBytes(facturaXml)
pdfBytes = ec.service.sync().name("mchile.sii.dte.DteContentServices.generate#Pdf").parameters(
        [xmlLocation:xmlContentLocation, templatePartyId:issuerPartyId, invoiceMessage:invoiceMessage, draft:draft, formatoPdf:formatoPdf]).call().pdfBytes

if (draft) {
    previewPdf = pdfBytes
    xmlContentFile.delete()
} else {
    ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentContent").parameters(createMapBase+[fiscalTaxDocumentContentTypeEnumId:'Ftdct-Pdf', contentLocation:pdfContentLocation]).call()
    ec.resource.getLocationReference(pdfContentLocation).putBytes(pdfBytes)

    // Cedible-PDF eligibility follows the canonical is#CedibleDte read (data contract dte-cedible-eligibility):
    // only credit facturas (33/34/43/46 con formaPago=Credito) and referenced guías (52) are cedible — NOT
    // export (110/111/112), contado/gratuita facturas, nor boletas. Mirrors regenerate#Pdf's generateCedible gate.
    boolean generateCedible = ec.service.sync().name("mchile.sii.dte.DteContentServices.is#CedibleDte")
            .parameters([fiscalTaxDocumentId:dteEv.fiscalTaxDocumentId]).call().isCedible
    if (generateCedible) {
        pdfCedibleBytes = ec.service.sync().name("mchile.sii.dte.DteContentServices.generate#Pdf").parameters(
                [xmlLocation:xmlContentLocation, templatePartyId:issuerPartyId, invoiceMessage:invoiceMessage, draft:draft, formatoPdf:formatoPdf, cedible:true]).call().pdfBytes
        pdfCedibleContentLocation = "${storageBaseUrl}/dte/${rutOrganizacion}/DTE-${tipoDte}-${folio}-cedible.pdf"
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentContent").parameters(createMapBase+[fiscalTaxDocumentContentTypeEnumId:'Ftdct-PdfCedible', contentLocation:pdfCedibleContentLocation]).call()
        ec.resource.getLocationReference(pdfCedibleContentLocation).putBytes(pdfCedibleBytes)
    }

    // Creación de registro en FiscalTaxDocumentAttributes
    createMap = [fiscalTaxDocumentId:dteEv.fiscalTaxDocumentId, amount:totalInvoice, fechaEmision:fechaEmision, fechaVencimiento:fechaVencimiento, anulaBoleta:anulaBoleta, folioAnulaBoleta:folioAnulaBoleta, montoNeto:totalNeto, tasaImpuesto:19,
                 montoExento:totalExento, montoIVARecuperable:montoIVARecuperable, razonSocialEmisor:razonSocialOrganizacion, razonSocialReceptor:razonSocialReceptor, medioPago:medioPago]
    ec.context.putAll(ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentAttributes").parameters(createMap).call())
    fiscalTaxDocumentId = dteEv.fiscalTaxDocumentId

    // Creación de referencias en BD
    Integer nroLinea = 0
    originalReferenciaList.each { referencia ->
        nroLinea++
        tipoEnumEv = ec.entity.find("moqui.basic.Enumeration").condition("enumId", referencia.fiscalTaxDocumentTypeEnumId).one()
        esTipoTributario = (tipoEnumEv?.parentEnumId in ['Ftdt-DT','Ftdt-DTE'])
        if (tipoEnumEv)
            tipoDocumento = tipoEnumEv.enumCode
        else
            tipoDocumento = referencia.tipoDocumento
        if (referencia.rutEmisorFolio) {
            rutEmisorFolio = referencia.rutEmisorFolio
        } else if (esTipoTributario) {
            // Mismo rut del emisor del presente documento
            rutEmisorFolio = rutEmisor
        } else {
            rutEmisorFolio = null
        }
        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
                .parameters([fiscalTaxDocumentId:fiscalTaxDocumentId, referenciaTypeEnumId:'RefDteTypeFiscalTaxDocument', fiscalTaxDocumentTypeEnumId:referencia.fiscalTaxDocumentTypeEnumId,
                             folio:referencia.folio, fecha: referencia.fecha, codigoReferenciaEnumId:referencia.codigoReferenciaEnumId, razonReferencia:referencia.razonReferencia,
                             rutEmisorFolio:rutEmisorFolio, nroLinea:nroLinea, tipoDocumento:tipoDocumento]).call()
    }
    ec.service.sync().name("mchile.sii.dte.DteModificationRegistrationServices.check#DteModificationReferences").parameter("fiscalTaxDocumentId", fiscalTaxDocumentId).call()
}

if (importInvoiceFromXml) {
    // Same rationale as generaBoleta.groovy: use the CAF owner when issuer is a
    // PrtOrgRollup descendant of the CAF holder.
    cafOwnerForLoad = folioResult?.cafOwnerPartyId ?: issuerPartyId
    outMap = ec.service.sync().name("mchile.sii.dte.DteLoadServices.load#DteFromDom").parameters([domNode:doc2, organizationPartyIdAsOwnerWhenCreating:cafOwnerForLoad, sendResponse: false,
                                                                                                  createUnknownIssuer:false, requireIssuerInternalOrg:true, createUnknownReceiver:true, requireReceiverInternalOrg:false]).call()
    outMap.errorMessages.each { errorMessage ->
        ec.message.addError(errorMessage)
    }
}

return