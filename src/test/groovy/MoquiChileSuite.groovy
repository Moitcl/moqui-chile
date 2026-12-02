/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */

import org.junit.platform.suite.api.SelectClasses
import org.junit.platform.suite.api.Suite
import org.junit.jupiter.api.AfterAll
import org.moqui.Moqui

/**
 * MoquiChile Component Test Suite
 * Following enterprise patterns from mantle-usl for Chilean localization testing
 * 
 * Comprehensive testing structure covering:
 * - RUT validation utilities
 * - Complete DTE generation testing (all document types via unified services)
 * - CAF auto-request system testing
 * - Email processing integration with new entity structure
 * - MIME filename decoding for RFC 2047 compliance
 */
@Suite
@SelectClasses([
    General.RutTests.class,                              // Chilean RUT validation utilities
    DTE.DteGenerationTests.class,                        // All DTE types via generate#Factura and generate#Boleta services + DTE round-trip consistency tests
    DTE.TestDteOrgSeedCafAvailabilityTests.class,        // Ticket 107460: seed-data CAF for TEST-DTE-ORG/Ftdt-33 (TestDteFolios.xml) is available without any Spock setupSpec() running first
    DTE.DteEnvioSignatureTests.class,                    // EnvioBOLETA and EnvioDTE outer (SetDTE) and inner (Documento) XML signature verification
    DTE.EnvioDteAckValidationFailureTests.class,         // Ticket 108292 AC2: ack schema validation failure sets ackValidationFailed, adds no error, keeps the DTE association intact
    DTE.EnvioChunkingTests.class,                        // Ticket 104153: create#PendingEnvioDteForSii splits each issuer's documents into envíos of <= maxDocumentsPerEnvio (SII 500 limit)
    DTE.DteGenerationRoundingTests.class,               // DTE rounding consistency tests (detects MontoItem sum vs MntTotal discrepancies)
    DTE.DteHalfPesoIntegrationTests.class,               // Half-peso unit price integration tests (API and Order paths)
    DTE.DteNetBrutoEquivalenceTests.class,               // Net/Bruto input equivalence tests + NC/ND gross mode inheritance
    DTE.DteDiscountSurchargeTests.class,                 // Discount and surcharge calculation tests (afecto/exento, fixed/percentage)
    DTE.DteConstituyeVentaGuardTests.class,              // Ticket 101726: duplicate-sale guard (guía Ftdt-52 constituye venta only with IndTraslado-1/9)
    DTE.CafAutoRequestTests.class,                       // CAF auto-request system testing
    DTE.DteCafAutoRequestIntegrityTests.class,           // Ticket 103953: rollup-robust folio availability + phantom-CAF integrity guard + threshold-equality trigger
    DTE.DteFolioTestServicesTests.class,                 // generate#TestCaf produces signing-capable PKCS#8 private keys
    DTE.CafFrmaValidationTests.class,                    // CAF registration: SII FRMA signature + key-pair validation, enforce/warn/off (ticket 101737)
    DTE.SiiTimbrajeMessageTests.class,                   // Ticket 103803: parse the real SII message from a rejected of_genera_folio page
    DTE.DteModificationCascadeTests.class,               // DTE modification cascade (NC/ND monto modificado propagation) + ticket 107022 (anula/corrige-texto ordering + folio-collision root cause)
    DTE.DtePdfGenericTemplateSpec.class,                 // Received-DTE PDF generation via neutral generic templates (regression guard)
    DTE.DtePdfMultiPageSpec.class,                       // carta multi-page pagination + continuo sizing regression (ticket 103372)
    DTE.CasaMatrizRealTests.class,                       // Ticket 107730: load#DteConfig Casa Matriz fallback/precedence/inheritance, check#IssuerDteReadiness regression, DirOrigenToCasaMatrizBatch migration (incl. multi-batch keyset-cursor pagination), update#PartyDteParameters persistence
    DTE.DteRcofResumenTests.class,                       // Ticket 107743: get#ResumenRcof computes Resumen amounts at the AGGREGATE (SII RVD "MntIva = MntNeto x TasaIVA"), not as a sum of per-document rounded amounts; SII Set de Pruebas 5-boleta sample + all-exento + cancelled-folio-in-range cases
    DTE.GeneraBoletaFolioExhaustedTests.class,           // Ticket 107969: generaBoleta.groovy propagates get#Folio's "no folios disponibles" error cleanly instead of NPE-ing on folioResult.cafFragment
    DTE.PendingEnvioDteForReceiversGroupingTests.class,  // Ticket 108172: create#PendingEnvioDteForReceivers keyed its per-receiver map lookup by receiverPartyId while storing by receiverPartyIdValue, dropping all but the last pending DTE per (issuer, receiver RUT) per run
    DTE.PendingEnvioDteForReceiversDteConfigScopingTests.class, // Issuer with PartyDteParams config but no OrgInternal PartyRole is picked up by create#PendingEnvioDteForReceivers (ticket 108173)
    DTE.PendingEnvioDteForReceiversBatchSizeTests.class, // Ticket 108174: create#PendingEnvioDteForReceivers caps its FiscalTaxDocument query with batchSize, oldest-first, mirroring create#PendingEnvioDteForSii
    DTE.ReenviarEnvioDteReceiverTests.class,             // Ticket 108191: reenviar#EnvioDteReceiver (resend XML to receiver, not gated on sentRecStatusId, with optional per-send destination-address override persisted on destinationEmailAddressOverride and consumed by send#PendingEnvioDteReceiver)
    EmailProcessing.DteEmailProcessingTests.class,      // DteEmailProcessing entity CRUD and workflow testing
    EmailProcessing.DteEmailProcessingEnvioTests.class, // DteEmailProcessingEnvio entity and composite key testing
    EmailProcessing.EmailProcessingIntegrationTests.class, // Complete email processing workflow integration tests
    EmailProcessing.DteProcessingSpec.class,             // Integration tests for DTE processing with MIME decoding
    General.MimeDecodingSpec.class,                    // Unit tests for MIME filename decoder service
    General.PartyNameNotFoundTests.class,              // Ticket 107548: get#PartyName returns "" (not NPE) when the Party entity-find-one returns null
    General.SiiDateNormalizationSpec.class,             // Unit tests for normalize#SiiDate (ISO/dd-MM-yyyy/dd-MM-yyyy normalization, ticket 103301)
    contracts.DteSentRecStatusContractTests.class,      // Data contract: dte-sent-rec-status (statuscode uniqueness, tieneReclamos predicate, writer-transition validity)
    contracts.DteEnvioStatusContractTests.class,        // Data contract: dte-envio-status (every writer/reader statusId literal is a defined DteEnvio StatusItem)
    contracts.ProductVatExemptionCategoryContractTests.class, // Data contract: product-vat-exemption-category (ClVatTax* membership precedence over moit.dte.ProductDefaultIsExento default)
    contracts.PartyDteCertificateDelegationContractTests.class, // Data contract: party-dte-certificate-delegation (DTE-generator party = cert-bearing party; full-cert AND, delegated-cert, scoping via get#DteGeneratorParties)
    contracts.DteGeneratorPartiesDistinctRutTests.class,        // get#DteGeneratorParties distinctRutOnly: collapse same-RUT sub-units to the RUT owner, preserve distinct-RUT descendants (received-DTE per-RUT dedup)
    contracts.DteEnvioFiscalDocumentMembershipContractTests.class, // Data contract: dte-envio-fiscal-document-membership (membership rows reference existing endpoints; composite PK dedup; canonical roster finder)
    contracts.DteEnvioInternalIdCorrelationContractTests.class, // Data contract: dte-envio-internal-id-correlation (envio resolved by internalId only; internalId vs trackId are distinct keys)
    contracts.DteEnvioRetryBookkeepingContractTests.class, // Data contract: dte-envio-retry-bookkeeping (escalation targets are defined statuses; unified attemptCount < maxFail boundary)
    contracts.FiscalTaxDocumentIssuedStatusContractTests.class, // Data contract: fiscal-tax-document-issued-status (ISSUED/LIBRO groups defined; writer statuses + transitions valid; libro pair canonical)
    contracts.DteDocTypeClassificationContractTests.class, // Data contract: dte-doc-type-business-classification-lists (every type has grouping parent; finder groups match seed; boleta sublist canonical)
    contracts.RespuestaEnvioDteTipoDteContractTests.class, // Regression guard (ticket 108292): processEnvioDte.groovy's RESPUESTA_ENVIO_DTE_TIPO_DTE_VALIDOS must match SiiTypes_v10.xsd's DTEType enum, or a DTE outside it (e.g. tipo 43) fails validateDocumentSii and silently rolls back the whole envío
    contracts.FiscalTaxDocumentTypeSiiCodeContractTests.class, // Data contract: fiscal-tax-document-type-sii-code (siiCode<->moquiCode inverses; boleta set canonical; emittable types valid)
    contracts.DteSentAuthStatusContractTests.class, // Data contract: dte-sent-auth-status (accepted pair canonical+defined; written sentAuth statuses defined; SII ESTADO targets defined)
    contracts.DteCodigoReferenciaContractTests.class, // Data contract: dte-codigo-referencia (MCHRefDteCode* enumCode == SII CodRef 1/2/3; single FtdCodigoReferencia enumType; canonical CodRef->enumId read)
    contracts.DteTrackidCorrelationKeyContractTests.class, // Data contract: dte-trackid-correlation-key (marcarEnviados#Documentos propagates trackId + Ftd-SentAuthUnverified; canonical get#FiscalTaxDocumentListByTrackId reconciliation)
    contracts.CafAvailableFolioReadContractTests.class, // Data contract: caf-available-folio-read (CafDetail.availableFolios formula; Caf type field resolves to FiscalTaxDocumentType enum)
    contracts.EntityFilterDteTenantScopeContractTests.class, // Data contract: entity-filter-dte-tenant-scope (EntityFilter.filterMap scoping keys for FiscalTaxDocument/DteEnvio; behavioral halves blocked by ADMIN bypass — see class header)
    contracts.CafFolioReservationKeyContractTests.class, // Data contract: caf-folio-reservation-key (placeholder id == load#CafInternal key; get#Folio consumes lowest NotIssued folio in active CAF range; FiscalTaxDocumentIssuerNumber identity-tuple uniqueness)
    contracts.NationalTaxIdentifierLookupContractTests.class, // Data contract: national-tax-identifier-lookup (PartyAndIdentification view discriminates RUT/RUN by partyIdTypeEnumId; idValue alone is not a key; IN-clause lookup is order-independent)
    contracts.RutCheckDigitValidityContractTests.class, // Data contract: rut-check-digit-validity (check#Rut EECA rejects invalid DV on PartyIdentification create/update; all seeded RUT/RUN verify clean via verify#Rut)
    contracts.InvoiceGrossNetModeContractTests.class, // Data contract: invoice-gross-net-mode (Invoice.montosBrutos is the single source of truth; NC/ND inherit referenced invoice's mode via get#InvoiceGrossNetMode; gross mode preserves IVA)
    contracts.CafValidity6MonthWindowContractTests.class, // Data contract: caf-validity-6month-window (get#MaximaFechaAutorizacion is the canonical 6-month boundary; get#Folio skips+deactivates expired CAFs; check#FolioAvailability agrees at the day boundary)
    contracts.CafCryptoIdentityPayloadContractTests.class, // Data contract: caf-crypto-identity-payload (load#CafInternal parses+stores cafFragment/privateKey/keyType/rut; get#Folio re-emits the payload; generaBoleta/Factura embed it into the TED timbre)
    contracts.CafFolioRollupOwnerRebindContractTests.class, // Data contract: caf-folio-rollup-owner-rebind (get#Folio resolves the PrtOrgRollup CAF owner + rebinds the placeholder issuerPartyId to the requester; delete#Dte reverses the rebind)
    contracts.CafAutoRequestConfigContractTests.class, // Data contract: caf-auto-request-config (run#CafAutoRequest scans only isActive=Y configs, honors rate limit + threshold; process#CafAutoRequest logs every attempt; get#CafAutoRequestConfig canonical read)
    contracts.SiiAccessLogAuditContractTests.class, // Data contract: sii-access-log-audit (SiiAccessLog append-only ledger; enum vocabulary seeded; SiiartSuccess vs SiiartFailure subtree partition centralized in get#SiiAccessStatusByPurpose; rows immutable)
    contracts.SiiProductionEnvironmentFlagContractTests.class, // Data contract: sii-production-environment-flag (resolve#IsProductionFlags derives flag = systemIsProduction && PartySetting; nearest-ancestor PrtOrgRollup inheritance with own-setting-wins)
    contracts.SiiReceptionEstadoCodesContractTests.class, // Data contract: sii-reception-estado-codes (get#SiiEstadoMapping centralizes SII envio/documento ESTADO -> Moqui status vocabulary; verifica#DocumentoEnSii routed through it; unknown codes flagged)
    contracts.DteAcuseRecepEstadoCodeContractTests.class, // Data contract: dte-acuse-recep-estado-code (classify#EstadoRecepDte single-sources estadoRecepDte 0/1/2 -> ACCEPTED_OK/ACCEPTED_DISCREPANCIES/REJECTED bucket+predicates; producer verdict set {0,1,2} closed -> UNKNOWN otherwise)
    contracts.DteItemTypeExtensionsContractTests.class, // Data contract: dte-item-type-extensions (marker ItemTypes seeded; ItemTCChlDte family has unique enumCode; get#DteItemTypeByCode resolves inbound SII Otros-Impuestos code -> enumId)
    contracts.FormaPagoContractTests.class, // Data contract: ftd-forma-pago-enum (FiscalTaxDocumentFormaPago enumCode == SII FmaPago 1/2/3; Gratuita is sole enumCode '3'; get#FormaPagoEnumIdFromFmaPago round-trips enumCode<->enumId)
    contracts.DteEmailProcessingStatusSeedContractTests.class, // Data contract: dte-email-processing-status-seed (DteEmailProcessing StatusItem set is unique+coded; get#DteEmailProcessingStatusList returns that set; writer statuses seeded)
    contracts.DteGenerationPreferencesContractTests.class, // Data contract: dte-generation-user-preferences (mchile.dte.* keys seeded as UserPreferenceKey + ALL_USERS default; doctrine default values; get#DteGenerationPreferences returns non-null Booleans)
    contracts.DteSchemaValidationFailureNotificationContractTests.class, // Data contract: dte-schema-validation-failure-notification (DTE_SCHEMA_VALIDATION_FAILURE NotificationTopic seed shape; titleTemplate vars are all producer-suppliable)
    contracts.GuiaDespachoContractTests.class, // Data contract: guia-despacho-fiscal-document-extension (indTraslado/anulacion enum domains; sale guia carries invoice DTE; GuiaDespacho 1:1 extends guia-type FiscalTaxDocument via GuiaDespachoDetails)
    contracts.ShipmentTrasladoDespachoSiiIndicatorContractTests.class, // Data contract: shipment-traslado-despacho-sii-indicator (Shipment indTrasladoEnumId/tipoDespachoEnumId are seeded IndTraslado/TipoDespacho enums; get#SiiCode emits the seeded enumCode as the SII transport number)
    contracts.FtdSiiActionDeadlineContractTests.class, // Data contract: ftd-sii-action-deadline (calculate#FechaLimiteAccionSii = recepcion local-midnight + 9 days, null->null; FechaLimiteAccionSii EECA maintains the persisted attribute on write)
    contracts.PartyBusinessActivityGiroContractTests.class, // Data contract: party-business-activity-giro (PartyGiro.isPrimary canonical token Primario/Secundario; get#GiroPrimario resolves the single primary or deterministic order-by giroId fallback; PartyBusinessActivities active-window honored)
    contracts.OrgInternalRoleContractTests.class, // Data contract: org-internal-role-issuer-discriminator (get#IsPartyOrgInternal == PartyRole[OrgInternal] existence; seeded COWORK internal; EngItemsSales/EngItemsPurchase enum groups seeded via EnumGroupMember)
    contracts.InvoiceStatusDteLifecycleContractTests.class, // Data contract: invoice-status-dte-lifecycle (get#InvoiceIssuingInfo computes invoiceToStatusId + validStatusIdList gate: sales InProcess->Finalized, purchase Received->Approved, invalid source rejected; delete#Dte reverts OrgInternal-issued; InvoiceRequiresManualIntervention seeded)
    contracts.FtdModificationStatusContractTests.class, // Data contract: ftd-modification-status (Ftdms* StatusItems defined; get#FiscalTaxDocumentModificationState matches aggregate amount; cancel#Dte guard rejects revoked/modified via the finder)
    contracts.FiscalTaxDocumentContentTypeContractTests.class, // Data contract: fiscal-tax-document-content-type (every FiscalTaxDocumentContent enumId in TaxDocumentContentType; store#DteContent/get#DteContent round-trips a blob located BY ENUM; written row carries the requested enum)
    contracts.DteContentStorageBaseUrlContractTests.class, // Data contract: dte-content-storage-base-url (BASE get#DocumentStorageBaseUrl env-or-default resolver; moit.dte.DocumentStorageBaseUrl PartySettingType seeded; per-party/PrtOrgRollup resolution is the moit-utils override - finding)
    contracts.DteImportOwnerSelectionContractTests.class, // Data contract: dte-import-owner-selection-setting (DteLoadUse*AsOwner Y/N seed; get#PartyIdProcessingDetailForEnvio mutual-exclusivity error + PrtOrgRollup top-ancestor owner; issuer-flag gap is a finding)
    contracts.PartyIdByRutHierarchyResolutionTests.class, // get#PartyIdByRut disambiguates same-RUT candidates across a PrtOrgRollup hierarchy to the top ancestor before failing on duplicate; genuine (no-common-ancestor) ambiguity still fails
    contracts.VerificaEnvioEnSiiIssuerPartyIdTests.class, // Ticket 108152: verifica#EnvioEnSii reads envio.issuerPartyId directly (like verifica#EnvioBoletaEnSii) instead of re-deriving it via a RUT match that can land on an unrelated tenant's duplicate Party sharing the same RUT
    contracts.AnularFoliosPreflightTests.class, // anular#Folios pre-flight unit tests: motivo/range/rutEmp validation gates; local-status abort with zero side effects; idempotent all-Cancelled short-circuit writes zero SiiAccessLog rows (NOT a data contract -- live SII round-trip is out of scope, same limitation as request#NewCaf/reobtain#Caf)

    contracts.DteEnvioTypeContractTests.class, // Data contract: dte-envio-type-enum (DteEnvioType writer/reader literals defined; inbound enumCode -> process#<enumCode> service resolves, send/generate-only excluded; get#ValidEnvioTypeList)
    contracts.ReferenciaDteTypeContractTests.class, // Data contract: referencia-dte-type-discriminator (referenciaTypeEnumId under ReferenciaDteType, not Factura; add#*Reference set discriminator matching populated FK; get#ReferencesForDocument)
    contracts.DteCedibleEligibilityContractTests.class, // Data contract: dte-cedible-eligibility (is#CedibleDte = type + formaPago credito + RefDteTypeShipment-backed guía, NOT a flat type-set; is#AcceptanceEligibleDteType single-sources the acceptance set; Ftdct-PdfCedible content only on cedible docs)
    contracts.ChileVatRateIvaLineContractTests.class, // Data contract: chile-vat-rate-iva-line (get#VatTaxRate==0.19; calculate#SalesTaxForInvoice writes ItemVatTax/CL_SII; recompute yields a single VAT line)
    contracts.PaymentInstrumentChileEnumContractTests.class, // Data contract: payment-instrument-chile-enum (PiLetra/PiPersonalCheckDate/PiCompanyCheckDate seeded; get#PaymentMethodInfoForInstrument maps each Pi* to its SII medioPago/formaPago, OT/3 fallback)
    contracts.DtePaymentTermsResolutionContractTests.class, // Data contract: dte-payment-terms-resolution (resolve#DtePaymentTerms precedence per axis; 0-day/contado SettlementTerm on unpaid invoice guarded to Ftdfp-Credito; medioPago override>instrument>PartyDteParams default>PE; export types bypass FmaPago; formaPago==enumCode parity)
    contracts.InvoiceItemDteRoundingReconciliationContractTests.class, // Data contract: invoice-item-dte-rounding-reconciliation (ItemDteRoundingAdjust seeded; enforce#RoundedTotalInvoiceItem reconciles CLP item lines to the rounded total via the adjust child line)
    contracts.ExchangerateContractTests.class, // Data contract: chile-currency-exchange-rate (factor not-null; get#ExchangerateValues rejects non-CLP; set#ExchangerateValue stores MchXrtDefault; local set->get round-trip)
    contracts.CurrentExchangeRateRefreshTests.class, // Ticket 107154: ensure#CurrentExchangeRates carries the most recent factor forward to today without calling any external API; no-op when already current; no-op when no prior rate exists
    contracts.BcentralDataSeriesMappingContractTests.class, // Data contract: bcentral-dataseries-mapping (get#ExchangerateDataSeriesDetail maps CLF/CLM/USD->F073.* under CHLBCENTRAL; DataSeriesValue keyed by series+date)
    contracts.CurrencyPeriodContractTests.class, // Data contract: chile-special-currency-period-semantics (CLM monthly window; get#ExchangeratePeriodDates CLF day-10 anchor; CLA=CLM*12; finder==writer window for CLM)
    contracts.ChileComunaRegionGeoResolutionContractTests.class, // Data contract: chile-comuna-region-geo-resolution (find#Comuna/find#Region resolve name->Geo.geoId via GeoAssocAndToDetail triplet; alt-name normalization; comuna geoId round-trip)
    contracts.ChileHolidayWorkEffortContractTests.class, // Data contract: chile-holiday-workeffort (calculate#Holidays canonical WorkEffort shape; HolidaysChile enum membership; create#YearHolidays idempotent; find#HolidaysOnDate by date)
    contracts.HolidayCategoryTaxonomyIdContractTests.class, // Data contract: holiday-category-taxonomy-id (every written WorkEffortCategoryAppl id is a seeded HolidayChl* category — no silent orphans; guards the HolidayChlReligious(English) vs HolidayChlReligioso(seeded) typo; finder filter id == producer id end-to-end)
    contracts.BoletaNetGrossXmlIndicatorContractTests.class, // Data contract: boleta-net-gross-xml-indicator (IndMntNeto=2 net boleta / MntBruto=1 gross factura wire indicator; omitted never 0; parse#Dte round-trips to montosBrutos)
    contracts.FiscalTaxDocumentTermContractTests.class, // Data contract: fiscal-tax-document-term-extension (FiscalTaxDocumentTerm resolves both parents; TermType leaf under FiscalTaxDocumentTermTypeGroup; enumCode == SII map key)
    contracts.PostalTaxContactPurposeContractTests.class, // Data contract: postal-tax-contact-purpose (requireTaxAddress true except Ftdt-39/41/56/61; get#ReceiverInfo reads PostalTax only; create#UnknownOrganization writes PostalTax)
    contracts.SiiSentinelRutContractTests.class, // Data contract: sii-sentinel-rut (60803000-K==CL_SII via get#SiiSentinel; case-insensitive; reserved-receiver RUT predicate; routing/issuer/import via predicate)
    contracts.DteSiiEventEligibilityContractTests.class, // Data contract: dte-sii-event-eligibility (get#DteSiiEventEligibility first-failing-rule verdict WrongType/ContadoOGratuito/PlazoVencido/YaAccionada; enviar#ReclamoAcuse routes through the read; single source for moit on-demand + moit-dte batch)
    sii.ReenableEnvioFailedToSendSpec.class // Ticket 108160: reenable#EnvioFailedToSend resets attemptCount to 0 on retry (was leaving it to climb unbounded across retry cycles)
])
class MoquiChileSuite {
    @AfterAll
    static void destroyMoqui() {
        Moqui.destroyActiveExecutionContextFactory()
    }
}