package com.turnerspost.shared

data class ScamAssessment(
    val isScam: Boolean,
    val score: Int,
    val category: String,
    val spokenReason: String,
    val shortTvReason: String
)

object OntarioScamDetector {

    private data class Rule(
        val category: String,
        val weight: Int,
        val patterns: List<Regex>,
        val spokenExplanation: String,
        val tvSummary: String
    )

    private val suspiciousLinkRegex = Regex(
        "(https?://|www\\.|bit\\.ly|tinyurl|t\\.co|rb\\.gy|cutt\\.ly|\\b[a-z0-9-]+\\.(top|xyz|info|click|icu|shop|vip|buzz|cc|ly|site|online)\\b)",
        RegexOption.IGNORE_CASE
    )
    private val official407Regex = Regex("https?://(www\\.)?407etr\\.com(/|$)", RegexOption.IGNORE_CASE)
    private val emailToSmsSenderRegex = Regex(".*@.*\\..*")
    private val foreignOrWeirdShortCode = Regex("^(\\+(?!1)[0-9]{7,}|00[0-9]{7,})$")

    private val rules = listOf(
        Rule(
            category = "FAKE HIGHWAY 407 / TOLL SCAM",
            weight = 70,
            patterns = listOf(
                Regex("\\b(407|etr|highway\\s*407|unpaid\\s+toll|toll\\s+invoice|toll\\s+bill|plate\\s+denial|serviceontario.*toll)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This looks like the fake Highway 407 or unpaid toll text scam going around Ontario. Real Highway 407 bills never threaten you over text with weird links.",
            tvSummary = "FAKE 407 TOLL SCAM"
        ),
        Rule(
            category = "FAKE CRA / GOVERNMENT THREAT",
            weight = 75,
            patterns = listOf(
                Regex("\\b(cra|canada\\s+revenue|service\\s+canada|social\\s+insurance|sin\\s+number|arrest\\s+warrant|rcmp|opp\\s+warrant|pension\\s+suspended|oas\\s+suspended|cpp\\s+suspended|tax\\s+refund.*claim)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This matches a fake government or CRA scam. The Canada Revenue Agency and Service Canada will never text you threats, warrants, or links to claim a refund.",
            tvSummary = "FAKE GOVERNMENT / CRA SCAM"
        ),
        Rule(
            category = "FAKE BANK / INTERAC E-TRANSFER SCAM",
            weight = 70,
            patterns = listOf(
                Regex("\\b(interac|e-?transfer|td\\s+bank|rbc|scotiabank|bmo|cibc|account\\s+locked|account\\s+suspended|unusual\\s+activity|verify\\s+your\\s+account|fraud\\s+alert.*click)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This matches a fake bank or Interac e-Transfer text scam. Never click a banking link from a text message; call the number on the back of your card instead.",
            tvSummary = "FAKE BANK / E-TRANSFER SCAM"
        ),
        Rule(
            category = "GIFT CARD / CRYPTO / WIRE PAYMENT DEMAND",
            weight = 85,
            patterns = listOf(
                Regex("\\b(gift\\s*card|apple\\s+card|google\\s+play\\s+card|steam\\s+card|itunes\\s+card|bitcoin|crypto|wire\\s+transfer|western\\s+union|moneygram)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This message asks for gift cards, crypto, or a wire transfer. That is a classic scam script used against people in Ontario.",
            tvSummary = "GIFT CARD / CRYPTO SCAM"
        ),
        Rule(
            category = "FAKE PARCEL / CANADA POST DELIVERY SCAM",
            weight = 65,
            patterns = listOf(
                Regex("\\b(canada\\s+post|purolator|fedex|ups|dhl|parcel\\s+held|package\\s+held|delivery\\s+failed|incomplete\\s+address|customs\\s+fee|redelivery\\s+fee)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This matches the fake Canada Post or parcel delivery text scam. Couriers do not ask you to click text links to pay customs or fix an address.",
            tvSummary = "FAKE DELIVERY TEXT SCAM"
        ),
        Rule(
            category = "FAKE FAMILY EMERGENCY / GRANDPARENT SCAM",
            weight = 75,
            patterns = listOf(
                Regex("\\b(hi\\s+grandpa|hey\\s+grandpa|hi\\s+dad.*new\\s+number|lost\\s+my\\s+phone.*money|need\\s+bail|in\\s+jail.*don't\\s+tell|broken\\s+phone.*text\\s+me|new\\s+number.*whatsapp)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This matches the fake family emergency or new-number scam. Always hang up and call your family member directly on their real phone number before sending any money.",
            tvSummary = "FAKE FAMILY EMERGENCY SCAM"
        ),
        Rule(
            category = "ONE-TIME PASSCODE / REMOTE ACCESS TRAP",
            weight = 75,
            patterns = listOf(
                Regex("\\b(send\\s+me\\s+the\\s+code|read\\s+me\\s+the\\s+code|6-?digit\\s+code|anydesk|teamviewer|quick\\s+support|remote\\s+access)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "Someone is asking for a security code or remote access to your device. Scammers use that to break into your bank or accounts.",
            tvSummary = "PASSCODE / REMOTE ACCESS SCAM"
        ),
        Rule(
            category = "LOTTERY / PRIZE / INVESTMENT SCAM",
            weight = 65,
            patterns = listOf(
                Regex("\\b(you\\s+won|winner|lottery|sweepstakes|claim\\s+your\\s+prize|guaranteed\\s+return|guaranteed\\s+profit|double\\s+your\\s+money|hydro\\s+one\\s+rebate|ontario\\s+rebate.*click)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This matches a fake prize, rebate, or guaranteed-profit scam. Real prizes and Ontario rebates never arrive out of the blue asking you to click a link or pay a fee.",
            tvSummary = "FAKE PRIZE / REBATE SCAM"
        ),
        Rule(
            category = "URGENCY & SECRECY PRESSURE",
            weight = 35,
            patterns = listOf(
                Regex("\\b(final\\s+notice|act\\s+immediately|within\\s+24\\s+hours|urgent\\s+action|do\\s+not\\s+tell|keep\\s+this\\s+secret|avoid\\s+legal\\s+action|suspended\\s+today)\\b", RegexOption.IGNORE_CASE)
            ),
            spokenExplanation = "This message uses urgent threats or asks you to act immediately, which is a major warning sign of a scam.",
            tvSummary = "URGENT THREAT RED FLAG"
        )
    )

    fun analyze(sender: String, body: String): ScamAssessment {
        val text = body.trim()
        if (text.isEmpty()) return ScamAssessment(false, 0, "", "", "")

        var totalScore = 0
        var topRule: Rule? = null
        var topWeight = 0

        val hasLink = suspiciousLinkRegex.containsMatchIn(text) && !official407Regex.containsMatchIn(text)
        if (hasLink) totalScore += 25

        if (emailToSmsSenderRegex.matches(sender.trim())) totalScore += 30
        if (foreignOrWeirdShortCode.matches(sender.trim().replace(" ", "").replace("-", ""))) totalScore += 25

        for (rule in rules) {
            if (rule.patterns.any { it.containsMatchIn(text) }) {
                totalScore += rule.weight
                if (rule.weight > topWeight) {
                    topWeight = rule.weight
                    topRule = rule
                }
            }
        }

        val isScam = totalScore >= 60
        if (!isScam) return ScamAssessment(false, totalScore, "", "", "")

        val reason = topRule?.spokenExplanation
            ?: "This message came from a suspicious address with a risky link that matches common text scams."
        val tvReason = topRule?.tvSummary ?: "SUSPICIOUS LINK SCAM"
        val category = topRule?.category ?: "KNOWN TEXT SCAM PATTERN"

        return ScamAssessment(true, totalScore, category, reason, tvReason)
    }
}
