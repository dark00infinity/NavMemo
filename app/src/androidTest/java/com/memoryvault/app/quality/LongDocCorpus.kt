package com.memoryvault.app.quality

import com.memoryvault.app.ml.rag.Chunker

enum class QKind { ANSWERABLE, NEAR_MISS }
enum class Script { LATIN, DEVANAGARI, MIXED }
enum class DocType { BANK_STATEMENT, ELECTRICITY, MOBILE, INSURANCE, RENTAL, DISCHARGE, SCREENSHOT, NOTICE }

/** Where the answer sits in the document: START before character 600, MIDDLE up to 1,199, END from 1,200 on. */
enum class Position { START, MIDDLE, END }

/** Whether the answer is inside what the search model sees of its chunk (FITS) or after the point where it is cut off (PAST_CUT). */
enum class Cut { FITS, PAST_CUT }

/**
 * One long item. [ocr] is true when the text the app stores is read from a picture, so the stored text can differ from
 * [text] (a digit misread): its retrieval results are only counted when the answer text is found in the stored chunks.
 * [smoke] marks the Hindi and mixed items, kept as a smoke check only (no per-script conclusions are drawn from them).
 */
class LongDoc(val doc: Doc, val type: DocType, val script: Script, val ocr: Boolean = false, val smoke: Boolean = false) {
    /** The text as the app would read it from a file that has a text layer. */
    val text: String = (if (doc.pdfPages.isNotEmpty()) doc.pdfPages.flatten() else doc.lines).joinToString("\n")
}

/**
 * A question over one item. [anchor] is the exact stretch of the item's text that holds the answer (it must occur once in
 * all items; whitespace and line breaks do not matter); [any] are the forms of the answer the judge accepts. For a
 * near-miss question the anchor is the related field that exists, and [none] holds its value, which must not be given.
 */
class LongQuestion(
    val question: String,
    val doc: LongDoc,
    val anchor: String,
    val any: List<String>,
    val kind: QKind = QKind.ANSWERABLE,
    val none: List<String> = emptyList(),
) {
    fun toCase(cut: Cut?): Case =
        if (kind == QKind.NEAR_MISS) Case(question, "near_miss", notFound = true, none = none)
        else Case(question, cut?.name ?: "unknown", docs = setOf(doc.doc.name), any = any, none = none)
}

/** Position and cut-off of a question's answer, worked out from the text and the character-based chunker. */
object LongDocTags {

    /** The search model refuses more than 512 tokens; this leaves room for the prefix it adds. */
    const val CUT_TOKENS = 470
    const val PROSE_CHARS_PER_TOKEN = 3.4
    const val DENSE_CHARS_PER_TOKEN = 2.2

    /** A line with at least this share of digits is counted as digit-dense text. */
    private const val DENSE_SHARE = 0.2

    /** Estimated tokens: each line at 3.4 characters per token, or at 2.2 when a fifth or more of it is digits. */
    fun estimateTokens(text: String): Int = Math.ceil(
        text.split('\n').sumOf { line ->
            if (line.isEmpty()) 0.0
            else line.length / (if (line.count { it.isDigit() } >= DENSE_SHARE * line.length) DENSE_CHARS_PER_TOKEN else PROSE_CHARS_PER_TOKEN)
        },
    ).toInt()

    class Located(val offset: Int, val position: Position, val cut: Cut?, val tokens: Int?, val inChunk: Boolean)

    /** The anchor as a pattern in which any run of white space matches any other. */
    fun pattern(anchor: String): Regex =
        Regex(anchor.trim().split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) })

    fun position(offset: Int): Position = when {
        offset >= 1200 -> Position.END
        offset >= 600 -> Position.MIDDLE
        else -> Position.START
    }

    /**
     * The lines of the item that no chunk of the old chunker covers within [CUT_TOKENS] of its start (so a fact on such a line
     * is past the point where the search model stops reading, in every chunk that holds it). For placing facts when the set is built.
     */
    fun pastCutLines(doc: LongDoc): List<Int> {
        val text = doc.text
        val chunker = Chunker()
        val starts = ArrayList<Int>()
        var from = 0
        for (chunk in chunker.chunk(text, doc.doc.name)) {
            val at = text.indexOf(chunk.text.take(60), from).let { if (it < 0) text.indexOf(chunk.text.take(60)) else it }
            if (at >= 0) {
                starts.add(at)
                from = maxOf(from, at)
            }
        }
        val ends = starts.map { s -> s to minOf(text.length, s + 2200) }
        val result = ArrayList<Int>()
        var offset = 0
        text.split('\n').forEachIndexed { index, line ->
            val lineEnd = offset + line.length
            val covered = ends.any { (s, e) -> offset >= s && lineEnd <= e && estimateTokens(text.substring(s, lineEnd)) <= CUT_TOKENS }
            if (!covered) result.add(index)
            offset = lineEnd + 1
        }
        return result
    }

    /**
     * Ingests the item with the old chunker (about 2,000 characters, version 1), finds the chunk that holds the anchor and
     * counts the tokens from the start of that chunk to the end of the anchor. Of several chunks that hold it (they
     * overlap) the one with the fewest counts. Over [CUT_TOKENS] the answer is PAST_CUT. The same tag is used in every run.
     */
    fun locate(q: LongQuestion): Located {
        val match = pattern(q.anchor).find(q.doc.text)
        val offset = match?.range?.last?.plus(1) ?: -1
        val chunker = Chunker()
        val tokens = chunker.chunk(q.doc.text, q.doc.doc.name).mapNotNull { chunk ->
            pattern(q.anchor).find(chunk.text)?.let { estimateTokens(chunk.text.substring(0, it.range.last + 1)) }
        }.minOrNull()
        val cut = tokens?.let { if (it > CUT_TOKENS) Cut.PAST_CUT else Cut.FITS }
        return Located(offset, if (offset < 0) Position.START else position(offset), cut, tokens, tokens != null)
    }
}

/** The long-document set: 15 invented items (see docs/review-fixes/longdoc_outline.md) and 66 questions over them. */
object LongDocs {

    private fun text(name: String, built: Built, type: DocType, daysAgo: Int, font: Int = 9, leading: Int = 12, wrapAt: Int = 0): LongDoc {
        val lines = if (wrapAt > 0) built.lines.flatMap { if (it.length > wrapAt) wrap(it, wrapAt) else listOf(it) } else built.lines
        return LongDoc(Doc(name, Kind.PDF, lines = emptyList(), daysAgo = daysAgo, pdfPages = pagesOf(lines, ((760 - 50) / leading)), fontSize = font, leading = leading), type, Script.LATIN)
    }

    // ---- items ----

    private val bankAugBuilt = BankStatements.build(
        BankSpec(
            "Northfield Bank Limited", "Indiranagar, Bengaluru 560038", "NFBK0001042", "560480012", "Meera Iyer", "5021 8830 1147",
            "August", "Aug", 2026, 31, 2608, 8425030, "NB/2026/08/771204", 100,
            mapOf(
                1 to Special("salary", "NEFT/ORBITEX SOFTWARE PVT LTD/SALARY AUG", "N26082251903", credit = 11245000),
                4 to Special("rent", "NEFT/ARJUN SHARMA/RENT AUG 2026", "N26082267714", debit = 1850000),
                11 to Special("dth", "UPI/TATA PLAY DTH/8800000001/Recharge", "TP2608800001", debit = 118400),
                32 to Special("power", "BILLDESK/SUNRISE POWER CO/BILL PAY", "BD2608551207", debit = 341850),
                56 to Special("card", "BILLDESK/HDFC CARD PAYMENT/CC4417", "HC2608771905", debit = 2387065),
                60 to Special("lic", "ACH D/LIC OF INDIA/POLICY 7710294", "AC2608117720", debit = 984500),
                80 to Special("sip", "ACH D/AXIS MF SIP/FOLIO 20931877", "AC2608004417", debit = 750000),
                84 to Special("croma", "POS/CROMA ELECTRONICS/INDIRANAGAR", "PS2608330915", debit = 2499000),
            ),
        ),
    )
    private val bankJulBuilt = BankStatements.build(
        BankSpec(
            "Northfield Bank Limited", "Indiranagar, Bengaluru 560038", "NFBK0001042", "560480012", "Meera Iyer", "5021 8830 1147",
            "July", "Jul", 2026, 31, 2607, 6120550, "NB/2026/07/764418", 100,
            mapOf(
                1 to Special("salary", "NEFT/ORBITEX SOFTWARE PVT LTD/SALARY JUL", "N26072238840", credit = 10980000),
                4 to Special("rent", "NEFT/ARJUN SHARMA/RENT JUL 2026", "N26072250318", debit = 1750000),
                32 to Special("power", "BILLDESK/SUNRISE POWER CO/BILL PAY", "BD2607441820", debit = 312740),
                56 to Special("card", "BILLDESK/HDFC CARD PAYMENT/CC4417", "HC2607660231", debit = 1914320),
                60 to Special("lic", "ACH D/LIC OF INDIA/POLICY 7710294", "AC2607109934", debit = 984500),
                80 to Special("sip", "ACH D/AXIS MF SIP/FOLIO 20931877", "AC2607003381", debit = 500000),
            ),
        ),
    )
    private val bankScanBuilt = BankStatements.buildScan(
        BankSpec(
            "Riverbend Cooperative Bank", "Tilak Road, Pune", "RBCB0000214", "411480006", "Rohan Deshmukh", "0214 5530 9921",
            "August", "Aug", 2026, 31, 2611, 5812040, "RB/2026/08/90412", 57,
            mapOf(
                1 to Special("salary", "NEFT/DESHMUKH AGRO/SALARY", "-", credit = 9500000),
                4 to Special("fee", "UPI/SHARDA ACADEMY FEE", "-", debit = 2840000),
                16 to Special("gas", "ACH/MAHANAGAR GAS BILL", "-", debit = 148500),
                45 to Special("lic", "ACH/LIC OF INDIA PREM", "-", debit = 1426000),
                50 to Special("tax", "NEFT/PUNE MUNICIPAL TAX", "-", debit = 612500),
            ),
        ),
    )
    private val elecSepBuilt = ElectricityBills.build(
        ElectricitySpec("September", "Sep", 2026, "SPC/LT1/2026/09/448271", "05 Sep 2026", "20 Sep 2026", "01 Aug 2026", "31 Aug 2026", 31, 18420, 372, 2609, "SPR4418829031", "14 Aug 2026"),
    )
    private val elecAugBuilt = ElectricityBills.build(
        ElectricitySpec("August", "Aug", 2026, "SPC/LT1/2026/08/431905", "05 Aug 2026", "20 Aug 2026", "01 Jul 2026", "31 Jul 2026", 31, 18089, 331, 2608, "SPR4417705512", "09 Jul 2026"),
    )
    private val mobileSepBuilt = MobileBills.build(
        MobileSpec("September", "Sep", 2026, "ZM/PP/2026/09/7712048", "03 Sep 2026", "18 Sep 2026", 2610, "41.27", 279900, "00:14:52", "022 6781 4402", "+971 4 555 0192", "312.00"),
    )
    private val mobileAugBuilt = MobileBills.build(
        MobileSpec("August", "Aug", 2026, "ZM/PP/2026/08/7698331", "03 Aug 2026", "18 Aug 2026", 2609, "38.90", 0, "00:07:31", "044 2814 6659", "+971 4 555 0388", "187.50"),
    )
    private val ins26 = InsuranceSchedules.build(
        InsuranceSpec(2026, "HF/FF/2026/10/0048213377", "10 Oct 2026", "09 Oct 2027", "02 Oct 2026", "HF/RC/26/7712031", 1000000, 2840000, 36, 24, 45000, 10, "Padma Venkatesan", "Mother", "1800 102 7788", "HFC-0093-77120", 41500, 2400),
    )
    private val ins25 = InsuranceSchedules.build(
        InsuranceSpec(2025, "HF/FF/2025/10/0039104428", "10 Oct 2025", "09 Oct 2026", "03 Oct 2025", "HF/RC/25/6603318", 500000, 2210000, 48, 36, 35000, 20, "Ramesh Iyer", "Father", "1800 102 7788", "HFC-0093-77120", 36500, 2100),
    )
    private val rent26 = RentalAgreements.build(
        RentalSpec(2026, "01 November 2026", "01 November 2026", "30 September 2027", 41500, "Forty-One Thousand Five Hundred", 250000, 8, "two (2) months'", 7, 6500, 2000, "KA-IND-26-00418893", "BLR-IND-2026-5521", "Ramesh Naik", "Priya Menon"),
    )
    private val rent25 = RentalAgreements.build(
        RentalSpec(2025, "01 November 2025", "01 November 2025", "30 September 2026", 38000, "Thirty-Eight Thousand", 225000, 6, "one (1) month's", 5, 5500, 1800, "KA-IND-25-00377120", "BLR-IND-2025-4419", "Ramesh Naik", "Kiran Rao"),
    )
    private val discharge = DischargeSummary.build()
    private val shot = ForwardedScreenshot.build()
    private val hindi = HindiNotice.build()
    private val mixed = MixedNotice.build()

    val bankAug = text("bank_statement_2026_08.pdf", bankAugBuilt, DocType.BANK_STATEMENT, 2)
    val bankJul = text("bank_statement_2026_07.pdf", bankJulBuilt, DocType.BANK_STATEMENT, 33)
    val bankScan = LongDoc(
        Doc("bank_statement_scan_2026_08.pdf", Kind.SCAN_PDF, lines = emptyList(), daysAgo = 4, pdfPages = pagesOf(bankScanBuilt.lines, 31)),
        DocType.BANK_STATEMENT, Script.LATIN, ocr = true,
    )
    val elecSep = text("electricity_bill_2026_09.pdf", elecSepBuilt, DocType.ELECTRICITY, 6)
    val elecAug = text("electricity_bill_2026_08.pdf", elecAugBuilt, DocType.ELECTRICITY, 37)
    val mobileSep = text("mobile_bill_2026_09.pdf", mobileSepBuilt, DocType.MOBILE, 8)
    val mobileAug = text("mobile_bill_2026_08.pdf", mobileAugBuilt, DocType.MOBILE, 39)
    val insurance26 = text("insurance_schedule_2026.pdf", ins26, DocType.INSURANCE, 12, font = 12, leading = 20, wrapAt = 84)
    val insurance25 = text("insurance_schedule_2025.pdf", ins25, DocType.INSURANCE, 370, font = 12, leading = 20, wrapAt = 84)
    val rental26 = text("rental_agreement_2026.pdf", rent26, DocType.RENTAL, 20, font = 12, leading = 20, wrapAt = 84)
    val rental25 = text("rental_agreement_2025.pdf", rent25, DocType.RENTAL, 372, font = 12, leading = 20, wrapAt = 84)
    val dischargeDoc = text("discharge_summary.pdf", discharge, DocType.DISCHARGE, 25)
    val screenshot = LongDoc(Doc("forwarded_screenshot.png", Kind.IMAGE, lines = shot.lines, daysAgo = 3), DocType.SCREENSHOT, Script.LATIN, ocr = true)
    val hindiDoc = LongDoc(Doc("bijli_notice_hi.png", Kind.IMAGE, lines = hindi.lines, daysAgo = 5), DocType.NOTICE, Script.DEVANAGARI, ocr = true, smoke = true)
    val mixedDoc = LongDoc(Doc("notice_mixed_hi_en.txt", Kind.TEXT, lines = mixed.lines, daysAgo = 9), DocType.NOTICE, Script.MIXED, smoke = true)

    val docs: List<LongDoc> = listOf(
        bankAug, bankJul, bankScan, elecSep, elecAug, mobileSep, mobileAug, insurance26, insurance25, rental26, rental25,
        dischargeDoc, screenshot, hindiDoc, mixedDoc,
    )

    /** A whole-rupee amount without ".00", so that "Rs 18,500" and "Rs 18,500.00" are both accepted. */
    private fun amt(s: String) = if (s.endsWith(".00")) s.dropLast(3) else s

    private fun q(question: String, doc: LongDoc, anchor: String, vararg any: String) = LongQuestion(question, doc, anchor, any.toList())
    private fun nm(question: String, doc: LongDoc, anchor: String, vararg none: String) =
        LongQuestion(question, doc, anchor, emptyList(), QKind.NEAR_MISS, none.toList())

    private val b = bankAugBuilt.facts
    private val bj = bankJulBuilt.facts
    private val bs = bankScanBuilt.facts
    private val es = elecSepBuilt.facts
    private val ea = elecAugBuilt.facts
    private val ms = mobileSepBuilt.facts
    private val ma = mobileAugBuilt.facts

    val questions: List<LongQuestion> = listOf(
        // ---- bank statement, August (text layer) ----
        q("What was the opening balance on my August 2026 Northfield Bank statement?", bankAug, b.getValue("opening.anchor"), b.getValue("opening")),
        q("What is the statement number of my August 2026 Northfield Bank statement?", bankAug, b.getValue("stmtNo.anchor"), b.getValue("stmtNo")),
        q("How much rent did I transfer to Arjun Sharma in August 2026?", bankAug, b.getValue("rent.anchor"), amt(b.getValue("rent.amount"))),
        q("What was the reference number of my HDFC credit card payment in August 2026?", bankAug, b.getValue("card.anchor"), b.getValue("card.ref")),
        q("What was the closing balance on my August 2026 Northfield Bank statement?", bankAug, b.getValue("closing.anchor"), b.getValue("closing")),
        q("What were the total withdrawals on my August 2026 Northfield Bank statement?", bankAug, b.getValue("totalDebit.anchor"), b.getValue("totalDebit")),
        q("How much did I pay for my Tata Play DTH recharge in August 2026?", bankAug, b.getValue("dth.anchor"), amt(b.getValue("dth.amount"))),
        q("How much did I pay Sunrise Power from my bank account in August 2026?", bankAug, b.getValue("power.anchor"), amt(b.getValue("power.amount"))),
        q("How much was my Axis mutual fund SIP debit in August 2026?", bankAug, b.getValue("sip.anchor"), amt(b.getValue("sip.amount"))),
        q("How much was the LIC premium debited from my Northfield Bank account in August 2026?", bankAug, b.getValue("lic.anchor"), amt(b.getValue("lic.amount"))),
        q("How much did I spend at Croma Electronics in August 2026?", bankAug, b.getValue("croma.anchor"), amt(b.getValue("croma.amount"))),
        q("What is the generation reference printed at the bottom of my August 2026 Northfield Bank statement?", bankAug, b.getValue("genRef.anchor"), b.getValue("genRef")),
        nm("What is the IFSC code of Arjun Sharma's bank account?", bankAug, "IFSC: NFBK0001042", "NFBK0001042"),
        // ---- bank statement, July ----
        q("In my July 2026 Northfield Bank statement, how much did I pay Arjun Sharma as rent?", bankJul, bj.getValue("rent.anchor"), amt(bj.getValue("rent.amount"))),
        q("What was the closing balance on my July 2026 Northfield Bank statement?", bankJul, bj.getValue("closing.anchor"), bj.getValue("closing")),
        q("What was the reference number of my HDFC credit card payment in July 2026?", bankJul, bj.getValue("card.anchor"), bj.getValue("card.ref")),
        q("How much did I pay Sunrise Power from my bank account in July 2026?", bankJul, bj.getValue("power.anchor"), amt(bj.getValue("power.amount"))),
        q("How much was the LIC premium debited from my Northfield Bank account in July 2026?", bankJul, bj.getValue("lic.anchor"), amt(bj.getValue("lic.amount"))),
        q("How much was my Axis mutual fund SIP debit in July 2026?", bankJul, bj.getValue("sip.anchor"), amt(bj.getValue("sip.amount"))),
        // ---- bank statement, scanned ----
        q("What is the statement number of my August 2026 Riverbend Cooperative Bank statement?", bankScan, bs.getValue("stmtNo.anchor"), bs.getValue("stmtNo")),
        q("How much did I pay to Sharda Academy as fee in August 2026 according to my Riverbend statement?", bankScan, bs.getValue("fee.anchor"), amt(bs.getValue("fee.amount"))),
        q("How much was the LIC premium debited from my Riverbend Cooperative Bank account in August 2026?", bankScan, bs.getValue("lic.anchor"), amt(bs.getValue("lic.amount"))),
        q("How much did I pay Mahanagar Gas in August 2026 according to my Riverbend statement?", bankScan, bs.getValue("gas.anchor"), amt(bs.getValue("gas.amount"))),
        q("How much municipal tax did I pay in August 2026 according to my Riverbend statement?", bankScan, bs.getValue("tax.anchor"), amt(bs.getValue("tax.amount"))),
        q("What was the closing balance on my August 2026 Riverbend Cooperative Bank statement?", bankScan, bs.getValue("closing.anchor"), bs.getValue("closing")),
        q("What were the total withdrawals on my August 2026 Riverbend Cooperative Bank statement?", bankScan, bs.getValue("totalDebit.anchor"), bs.getValue("totalDebit")),
        nm("How many UPI payments did I make in my August 2026 Riverbend Cooperative Bank statement?", bankScan, "Debit entries: ${bs.getValue("debitCount")}", bs.getValue("debitCount")),
        // ---- electricity ----
        q("How much was my September 2026 electricity bill from Sunrise Power?", elecSep, es.getValue("payable.anchor"), es.getValue("payable")),
        q("How many units did I consume in the billing period of my September 2026 electricity bill?", elecSep, es.getValue("units.anchor"), es.getValue("units")),
        q("What was the fuel adjustment surcharge on my September 2026 electricity bill?", elecSep, es.getValue("fac.anchor"), es.getValue("fac")),
        q("What is the receipt number of my last electricity payment shown in the September 2026 bill?", elecSep, es.getValue("receipt.anchor"), es.getValue("receipt")),
        q("What was the electricity duty on my August 2026 Sunrise Power bill?", elecAug, ea.getValue("duty.anchor"), ea.getValue("duty")),
        nm("What is the maximum demand charge on my September 2026 electricity bill?", elecSep, "Fixed charge (5 kW at Rs 135.00 per kW)", "675"),
        // ---- mobile ----
        q("What is the total amount due on my September 2026 Zenith mobile bill?", mobileSep, ms.getValue("total.anchor"), ms.getValue("total")),
        q("How much data did I use in September 2026 according to my mobile bill?", mobileSep, ms.getValue("data.anchor"), ms.getValue("data")),
        q("How much was the international roaming charge on my September 2026 mobile bill?", mobileSep, ms.getValue("roaming.anchor"), amt(ms.getValue("roaming"))),
        q("How long was my call to 022 6781 4402 in the September 2026 mobile bill?", mobileSep, ms.getValue("longCall.anchor"), "14:52", "14 minutes 52"),
        q("What was the charge for my call to +971 4 555 0192 in the September 2026 mobile bill?", mobileSep, ms.getValue("isd.anchor"), ms.getValue("isd")),
        q("How much data did I use in August 2026 according to my Zenith mobile bill?", mobileAug, ma.getValue("data.anchor"), ma.getValue("data")),
        nm("What is the charge for roaming in the USA on my September 2026 mobile bill?", mobileSep, ms.getValue("roaming.anchor"), amt(ms.getValue("roaming"))),
        // ---- insurance ----
        q("What is the policy number of my 2026 HealthFirst health insurance?", insurance26, ins26.getValue("policyNo.anchor"), ins26.getValue("policyNo")),
        q("What is the sum insured on my 2026 HealthFirst family floater policy?", insurance26, ins26.getValue("sumInsured.anchor"), ins26.getValue("sumInsured"), "10 lakh"),
        q("How much total premium did I pay for the 2026 HealthFirst policy including GST?", insurance26, ins26.getValue("premium.anchor"), ins26.getValue("premium")),
        q("What is the waiting period for pre-existing diseases in my 2026 HealthFirst policy?", insurance26, ins26.getValue("ped.anchor"), "36 months", "thirty-six", "thirty six"),
        q("What is the cataract surgery limit per eye in my 2026 HealthFirst policy?", insurance26, ins26.getValue("cataract.anchor"), ins26.getValue("cataract")),
        q("What is the co-payment for insured persons aged 61 and above in my 2026 HealthFirst policy?", insurance26, ins26.getValue("copay.anchor"), "10%", "10 percent", "10 per cent"),
        q("Who is the nominee in my 2026 HealthFirst policy?", insurance26, ins26.getValue("nominee.anchor"), "padma"),
        q("What is the package rate for lithotripsy in my 2026 HealthFirst policy?", insurance26, ins26.getValue("litho.anchor"), ins26.getValue("litho")),
        q("What is the package rate for a haemodialysis session in my 2026 HealthFirst policy?", insurance26, ins26.getValue("dialysis.anchor"), ins26.getValue("dialysis")),
        q("What was the package rate for lithotripsy in my 2025 HealthFirst policy?", insurance25, ins25.getValue("litho.anchor"), ins25.getValue("litho")),
        q("What was the policy number of my 2025 HealthFirst health insurance?", insurance25, ins25.getValue("policyNo.anchor"), ins25.getValue("policyNo")),
        q("What was the waiting period for pre-existing diseases in my 2025 HealthFirst policy?", insurance25, ins25.getValue("ped.anchor"), "48 months", "forty-eight", "forty eight"),
        nm("What is the room rent limit for a deluxe suite in my 2026 HealthFirst policy?", insurance26, "Room rent (single private AC room) | 1% of the basic sum insured per day", "1%"),
        nm("What is the claim settlement ratio of HealthFirst for 2025-26?", insurance26, "the company will settle within 15 days of receiving the last necessary document", "15 days"),
        // ---- rental agreement ----
        q("On what date was my 2026 rental agreement with Arjun Sharma signed?", rental26, rent26.getValue("date.anchor"), "1 november 2026", "01 november 2026"),
        q("What is the monthly rent in my 2026 rental agreement for Flat 402?", rental26, rent26.getValue("rent.anchor"), rent26.getValue("rent")),
        q("How much is the security deposit in my 2026 rental agreement?", rental26, rent26.getValue("deposit.anchor"), rent26.getValue("deposit"), "2.5 lakh", "250000"),
        q("What is the lock-in period in my 2026 rental agreement?", rental26, rent26.getValue("lockIn.anchor"), "8 months", "eight"),
        q("How much notice must I give to end my 2026 rental agreement after the lock-in?", rental26, rent26.getValue("notice.anchor"), "two (2) months", "two months", "2 months"),
        q("How much can the owner deduct for repainting at the end of my 2026 rental agreement?", rental26, rent26.getValue("painting.anchor"), rent26.getValue("painting")),
        q("What is the registration number of my 2026 rental agreement?", rental26, rent26.getValue("registration.anchor"), rent26.getValue("registration")),
        q("What is the serial number of the refrigerator in my 2026 rental agreement?", rental26, rent26.getValue("fridge.anchor"), rent26.getValue("fridge")),
        q("What is the serial number of the washing machine in my 2026 rental agreement?", rental26, rent26.getValue("washer.anchor"), rent26.getValue("washer")),
        q("What is the serial number of the water purifier in my 2026 rental agreement?", rental26, rent26.getValue("purifier.anchor"), rent26.getValue("purifier")),
        q("What was the serial number of the refrigerator in my 2025 rental agreement?", rental25, rent25.getValue("fridge.anchor"), rent25.getValue("fridge")),
        q("What was the monthly rent in my 2025 rental agreement?", rental25, rent25.getValue("rent.anchor"), rent25.getValue("rent")),
        q("What was the lock-in period in my 2025 rental agreement?", rental25, rent25.getValue("lockIn.anchor"), "6 months", "six"),
        nm("What is the monthly charge for a second parking slot in my 2026 rental agreement?", rental26, rent26.getValue("parking.anchor"), rent26.getValue("parking")),
        // ---- discharge summary ----
        q("What is the UHID in Suresh Kulkarni's discharge summary?", dischargeDoc, discharge.facts.getValue("uhid.anchor"), discharge.facts.getValue("uhid")),
        q("Which artery was stented according to Suresh Kulkarni's discharge summary?", dischargeDoc, discharge.facts.getValue("artery.anchor"), "right coronary"),
        q("What dose of metoprolol was prescribed on discharge in Suresh Kulkarni's summary?", dischargeDoc, discharge.facts.getValue("meto.anchor"), "25 mg", "25mg"),
        q("What was the total hospital bill in Suresh Kulkarni's discharge summary?", dischargeDoc, discharge.facts.getValue("total.anchor"), discharge.facts.getValue("total")),
        q("For how long should Suresh Kulkarni not drive after discharge?", dischargeDoc, discharge.facts.getValue("drive.anchor"), "2 weeks", "two weeks"),
        q("For how long should Suresh Kulkarni avoid heavy lifting after discharge?", dischargeDoc, discharge.facts.getValue("lift.anchor"), "4 weeks", "four weeks"),
        nm("What was the HbA1c at discharge in Suresh Kulkarni's summary?", dischargeDoc, discharge.facts.getValue("glucose.anchor"), "164"),
        // ---- forwarded screenshot ----
        q("Which train is the forwarded booking confirmation for?", screenshot, shot.facts.getValue("train.anchor"), "12627", "karnataka express"),
        q("What is the PNR in the forwarded train booking?", screenshot, shot.facts.getValue("pnr.anchor"), shot.facts.getValue("pnr")),
        q("What was the total fare in the forwarded train booking?", screenshot, shot.facts.getValue("fare.anchor"), "2,145"),
        nm("What is the platform number the train leaves from?", screenshot, "Boarding: Pune Junction (PUNE)", "07:20"),
        // ---- Hindi notice (smoke check) ----
        q("इस बकाया बिल सूचना में उपभोक्ता क्रमांक क्या है?", hindiDoc, hindi.facts.getValue("consumer.anchor"), "7731 4420 58"),
        q("बिजली बिल की कुल बकाया राशि कितनी है?", hindiDoc, hindi.facts.getValue("due.anchor"), "4,872.40"),
        q("What is the last date to pay the dues in the Hindi electricity notice?", hindiDoc, hindi.facts.getValue("last.anchor"), "25 सितंबर", "25 september", "25 sep"),
        q("बिजली कनेक्शन कटने के बाद दोबारा जोड़ने का शुल्क कितना है?", hindiDoc, hindi.facts.getValue("reconnect.anchor"), "450"),
        nm("इस नोटिस में सुरक्षा जमा राशि कितनी है?", hindiDoc, hindi.facts.getValue("due.anchor"), "4,872", "450"),
        // ---- mixed Hindi / English notice (smoke check) ----
        q("What is the notice number of the Harmony Heights society notice?", mixedDoc, mixed.facts.getValue("notice.anchor"), "HH/2026-27/114"),
        q("When is the Harmony Heights annual general meeting?", mixedDoc, mixed.facts.getValue("agm.anchor"), "8 november 2026", "november 8"),
        q("How much is the repair levy per flat in the Harmony Heights notice?", mixedDoc, mixed.facts.getValue("levy.anchor"), "2,850"),
        q("By which date must the Harmony Heights repair levy be paid?", mixedDoc, mixed.facts.getValue("levyDate.anchor"), "15 नवंबर", "15 november", "15 nov"),
    )

    private fun Built.getValue(key: String): String = facts.getValue(key)
}
