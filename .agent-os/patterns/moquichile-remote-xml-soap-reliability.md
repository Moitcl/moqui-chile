# remote-xml-soap Reliability: Null Response on Give-Up and Retry Configuration

MoquiChile provides the `remote-xml-soap` service type via
`cl.moit.moqui.remote.RemoteXmlsoapServiceRunner` (registered in `MoquiConf.xml`). Services of this
type (e.g. the SII `QueryEstDte` / `QueryEstUp` calls in `service/mchile/sii/dte/DteCommServices.xml`)
have two behaviors that every caller must know.

## Null result on exhausted retries — callers MUST null-guard

When the SOAP call throws `SOAPException` on every attempt, the runner logs

```
RemoteXmlsoapServiceRunner  Giving up on SOAP call after N attempts
```

and then does a **bare `return`** (`RemoteXmlsoapServiceRunner.groovy`, the `catch (SOAPException)`
give-up branch). It does **not** throw, and does **not** add an `ec.message` error. The service call
"succeeds" with a **null result map**, so every out-parameter of the SOAP service is null in the
caller's context.

Consequence: dereferencing the response wrapper NPEs on the *caller's* side, far from the real
cause:

```
XmlAction  Error running groovy script (java.lang.NullPointerException:
    Cannot get property 'getEstDteReturn' on null object)
```

**Pattern — guard the response wrapper before the first dereference:**

```xml
<service-call name="mchile.sii.dte.DteCommServices.verifica#DocumentoEnSiiCertification"
        in-map="context" out-map="context"/>
<if condition="getEstDteResponse == null || getEstDteResponse.getEstDteReturn == null">
    <return error="true" message="Sin respuesta del SII al consultar estado del DTE ${fiscalTaxDocumentId}, se reintentará en la próxima verificación"/>
</if>
```

Prefer a controlled `<return error="true">` (or an explicit retry-later state) so the record stays
in its unverified state and a later run retries it. Note the null check works because Moqui's
`ContextBinding` resolves absent variables to null instead of throwing (see
`moqui-agent-os/references/service_definition_practices.md`, ContextBinding section).

## Retry configuration: `reattemptAmount` / `reattemptPauseMilliseconds`

Retries are opt-in, configured as attributes **on the `<service>` node** of the remote-xml-soap
service definition:

| Attribute | Default | Meaning |
|-----------|---------|---------|
| `reattemptAmount` | `0` (no retries — one attempt total) | Number of re-attempts after the first failure |
| `reattemptPauseMilliseconds` | `1500` | Pause between attempts |

```xml
<service verb="verifica" noun="DocumentoEnSiiProduction" type="remote-xml-soap"
        location="https://palena.sii.cl/DTEWS/QueryEstDte.jws?WSDL" method="getEstDte"
        reattemptAmount="2" reattemptPauseMilliseconds="3000">
```

With the default `reattemptAmount=0`, "Giving up on SOAP call after 1 attempt" means a single
transient network error already yields the null-result behavior above — another reason the caller
guard is mandatory regardless of retry settings.

## Origin

Discovered in ticket 103202 (NPE in `verifica#DocumentoEnSii` when the SII certification endpoint
was unreachable).
