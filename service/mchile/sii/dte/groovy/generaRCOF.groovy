import org.w3c.dom.Document
import org.moqui.context.ExecutionContext
import cl.moit.dte.MoquiDTEUtils
import groovy.xml.MarkupBuilder

ExecutionContext ec = context.ec

if (fechaInicio > fechaFin) {
    ec.message.addError("Fecha fin debe ser mayor o igual a fecha inicio")
    return
}

// Recuperacion de parametros de la organizacion -->
ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameter("partyId", organizationPartyId).call())

// Get document storage base URL (includes tenant prefix when override is active)
storageUrlOut = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl").parameter("partyId", organizationPartyId).call()
storageBaseUrl = storageUrlOut.baseUrl

// Buscar lista de DTE 39 que se hayan emitido/anulado
mapBoleta = ec.service.sync().name("mchile.sii.dte.DteRcofServices.get#ResumenRcof").parameters([fechaInicio:fechaInicio, fechaFin:fechaFin, fiscalTaxDocumentTypeEnumId:'Ftdt-39', organizationPartyId:organizationPartyId, excludeFiscalTaxDocumentIds:excludeFiscalTaxDocumentIds]).call()
// Buscar lista de DTE 41
mapBoletaExenta = ec.service.sync().name("mchile.sii.dte.DteRcofServices.get#ResumenRcof").parameters([fechaInicio:fechaInicio, fechaFin:fechaFin, fiscalTaxDocumentTypeEnumId:'Ftdt-41', organizationPartyId:organizationPartyId, excludeFiscalTaxDocumentIds:excludeFiscalTaxDocumentIds]).call()
// Buscar lista de DTE 61 que anulen boletas
mapNotaCredito = ec.service.sync().name("mchile.sii.dte.DteRcofServices.get#ResumenRcof").parameters([fechaInicio:fechaInicio, fechaFin:fechaFin, fiscalTaxDocumentTypeEnumId:'Ftdt-61', organizationPartyId:organizationPartyId, excludeFiscalTaxDocumentIds:excludeFiscalTaxDocumentIds]).call()


// SecEnvio/Correlativo must increase by 1 on every re-send of the same period (ConsumoFolio_v10.xsd);
// count RCOF envíos already SENT (trackId assigned) for this issuer and this exact FchInicio/FchFinal.
periodoInicio = java.sql.Date.valueOf(fechaInicio.toString().take(10))
periodoFin = java.sql.Date.valueOf(fechaFin.toString().take(10))
rcofPeriodoList = ec.entity.find("mchile.dte.RCof")
        .condition("fechaInicio", periodoInicio).condition("fechaFin", periodoFin).list()
sentRcofCount = rcofPeriodoList.count { rcofRow ->
    envioRow = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", rcofRow.envioId)
            .condition("envioTypeEnumId", "Ftdt-Rcof").condition("issuerPartyId", organizationPartyId).one()
    envioRow != null && envioRow.trackId != null
}
secEnvio = sentRcofCount + 1
ec.logger.info("generaRCOF: período ${periodoInicio}..${periodoFin} ya tiene ${sentRcofCount} envío(s) RCOF enviados (trackId asignado); se usa SecEnvio/Correlativo=${secEnvio}")

tmst = ec.l10n.format(ec.user.nowTimestamp, "yyyyMMddHHmmssSSS")
idDocumento = "Rcof-" + tmst
String tmstFirmaResp = ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss")

StringWriter xmlWriter = new StringWriter()
MarkupBuilder xmlBuilder = new MarkupBuilder(xmlWriter)

String schemaLocation = 'http://www.sii.cl/SiiDte ConsumoFolio_v10.xsd'
xmlBuilder.ConsumoFolios(xmlns: 'http://www.sii.cl/SiiDte', 'xmlns:xsi': 'http://www.w3.org/2001/XMLSchema-instance', version: '1.0', 'xsi:schemaLocation': schemaLocation) {
    DocumentoConsumoFolios(ID: idDocumento) {
        Caratula(version: '1.0') {
            RutEmisor(rutOrganizacion)
            RutEnvia(rutEnviador)
            FchResol(fechaResolucionSii)
            // NroResol is 0 in Certification
            //NroResol(0)
            NroResol(numeroResolucionSii)
            FchInicio(fechaInicio)
            FchFinal(fechaFin)
            Correlativo(secEnvio)
            SecEnvio(secEnvio)
            TmstFirmaEnv(tmstFirmaResp)
        }
        // ConsumoFolio_v10.xsd:88 Resumen 1..3; 39 always, 41/61 only with folio activity.
        [39: mapBoleta, 41: mapBoletaExenta, 61: mapNotaCredito].each { tipoDocumento, resumen ->
            if (tipoDocumento == 39 || (resumen.cantDocUtilizados ?: 0) > 0) {
                Resumen {
                    TipoDocumento(tipoDocumento)
                    MntNeto(resumen.totalMontoNeto)
                    MntIva(resumen.totalMontoIva)
                    TasaIVA(19)
                    MntExento(resumen.totalMontoExento)
                    MntTotal(resumen.totalMontoTotal)
                    FoliosEmitidos(resumen.cantDocEmitidos)
                    FoliosAnulados(resumen.cantFoliosAnulados)
                    FoliosUtilizados(resumen.cantDocUtilizados)
                    resumen.rangosFoliosUtilizados.each { rangoField ->
                        RangoUtilizados {
                            Inicial(rangoField[0])
                            Final(rangoField[1])
                        }
                    }
                    // ConsumoFolio_v10.xsd:173-191 — RangoAnulados, same shape as RangoUtilizados (one
                    // element per range), declared right after it in the schema sequence.
                    resumen.rangosFoliosAnulados.each { rangoField ->
                        RangoAnulados {
                            Inicial(rangoField[0])
                            Final(rangoField[1])
                        }
                    }
                }
            }
        }
    }
}

uri = "#" + idDocumento

String rcofString = xmlWriter.toString()
//ec.logger.warn("Salida: "+rcofString)

xmlWriter.close()
Document doc2 = MoquiDTEUtils.parseDocument(rcofString.getBytes())
byte[] rcofXml = MoquiDTEUtils.sign(doc2, uri, pkey, certificate, uri, "DocumentoConsumoFolios")

xmlContentLocation = "${storageBaseUrl}/dte/${rutOrganizacion}/RCOF/RCOF-${idDocumento}.xml"
createMap = [envioTypeEnumId:'Ftdt-Rcof', issuerPartyId:organizationPartyId, rutEmisor:rutOrganizacion, receiverPartyId:receiverPartyId, statusId:"Ftde-Created", registerDate:ts, documentLocation:xmlContentLocation]
ec.context.putAll(ec.service.sync().name("create#mchile.dte.DteEnvio").parameters(createMap).call())
ec.context.putAll(ec.service.sync().name("create#mchile.dte.RCof").parameters([envioId:envioId, fechaInicio:fechaInicio, fechaFin:fechaFin]).call())

ec.resource.getLocationReference(xmlContentLocation).putBytes(rcofXml)

return