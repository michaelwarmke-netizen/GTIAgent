# GovTech Market-Gap Intelligence

Shared vocabulary for evaluating whether an organization should build a government technology product, partner with an existing vendor, or buy an established solution.

## Language

**Capability Area**:
A target technology domain or government request for proposals that the user wants evaluated for market gaps.
_Avoid_: Topic, prompt, market query

**Dossier**:
The cited trade-study output produced for a single **Capability Area**, containing a **Landscape Verdict**, ranked **Vendor Classifications**, and verifiable public-record citations.
_Avoid_: Report, summary, brief

**Landscape Verdict**:
The overall recommendation—build, partner/team, or buy/integrate—for a **Capability Area**.
_Avoid_: Overall score, final answer

**Vendor Classification**:
An individual company's build, partner/team, or buy/integrate category within a **Dossier**, allowing an overall build market to still highlight specific partnering candidates.
_Avoid_: Vendor rating, vendor label

**Classification Rationale**:
A short reason paired with a **Vendor Classification** explaining why a company received that label—for example, distinguishing a repeat research-grant mill from an early-stage unproven startup.
_Avoid_: Sub-label, reason text

**Mill Risk Score**:
A vendor-level indicator of how likely a company is to be a "grant mill" that repeatedly wins federal R&D grants (SBIR Phase I/II) without securing granted patents or achieving a **Production Transition**.
_Avoid_: SBIR score, spam score

**Production Transition**:
Verified evidence that a company moved beyond government-funded research into real production delivery, shown by formal commercialization contracts (Phase III) or substantial non-grant defense production spending.
_Avoid_: Phase III only, commercialization flag

**Phase II Window**:
The timing status of a company's most recent federal prototype grant (SBIR Phase II), which determines whether a government customer can still award follow-on production work directly without a full competitive re-bid.
_Avoid_: Expiration status, contract window

**Match Confidence**:
The level of certainty that records across separate public datasets—federal R&D grants, patent filings, and government contract spending—refer to the same company.
_Avoid_: Join quality, fuzzy score
