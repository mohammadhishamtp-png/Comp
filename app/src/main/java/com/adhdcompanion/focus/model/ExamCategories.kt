package com.adhdcompanion.focus.model

data class ExamCategoryOption(
    val id: String,
    val label: String,
    val shortLabel: String,
    val groupTitle: String,
    val competitionHint: String = ""
)

data class ExamCategoryGroup(
    val title: String,
    val options: List<ExamCategoryOption>
)

object ExamCategoryCatalog {

    val groups: List<ExamCategoryGroup> = listOf(
        ExamCategoryGroup(
            title = "School",
            options = listOf(
                ExamCategoryOption("school_primary", "Primary School · Class 1–5", "Class 1–5", "School"),
                ExamCategoryOption("school_middle", "Middle School · Class 6–8", "Class 6–8", "School"),
                ExamCategoryOption("school_9_10", "Class 9–10 · Board Exams", "Class 10 Boards", "School"),
                ExamCategoryOption("school_11_12_commerce", "Class 11–12 · Commerce & All Streams", "Class 11–12 Commerce", "School"),
                ExamCategoryOption("school_11_12_science", "Class 11–12 · Science", "Class 11–12 Science", "School"),
                ExamCategoryOption("school_11_12_arts", "Class 11–12 · Arts & Humanities", "Class 11–12 Arts", "School")
            )
        ),
        ExamCategoryGroup(
            title = "Entrance Exams",
            options = listOf(
                ExamCategoryOption("ent_jee", "JEE Main & Advanced · Class 11–12", "IIT JEE", "Entrance Exams", "18,826 IIT seats · 15+ lakh aspirants"),
                ExamCategoryOption("ent_neet", "NEET UG · Class 11–12", "NEET UG", "Entrance Exams", "1.1 lakh MBBS seats · 24+ lakh aspirants"),
                ExamCategoryOption("ent_jee_dropper", "JEE Dropper · Repeater", "JEE Dropper", "Entrance Exams", "18,826 IIT seats · every focused hour counts"),
                ExamCategoryOption("ent_neet_dropper", "NEET Dropper · Repeater", "NEET Dropper", "Entrance Exams", "Top 2% percentile focus race"),
                ExamCategoryOption("ent_cuet", "CUET UG", "CUET UG", "Entrance Exams", "Central University admissions"),
                ExamCategoryOption("ent_clat", "CLAT · Law Entrance", "CLAT", "Entrance Exams", "Top NLU seats"),
                ExamCategoryOption("ent_nda", "NDA · Defence Entrance", "NDA", "Entrance Exams", "UPSC NDA merit list")
            )
        ),
        ExamCategoryGroup(
            title = "University",
            options = listOf(
                ExamCategoryOption("uni_ug", "Undergraduate · College & Diploma", "Undergraduate", "University"),
                ExamCategoryOption("uni_pg", "Postgraduate · Masters & PhD", "Postgraduate", "University"),
                ExamCategoryOption("uni_gate", "GATE · M.Tech & PSU", "GATE", "University", "Top AIR & PSU shortlists"),
                ExamCategoryOption("uni_cat", "CAT · MBA Entrance", "CAT", "University", "99+ percentile IIM calls"),
                ExamCategoryOption("uni_placements", "Placements · Coding Interviews", "Placements & Coding", "University", "DSA + System Design mastery")
            )
        ),
        ExamCategoryGroup(
            title = "Government Exams",
            options = listOf(
                ExamCategoryOption("gov_upsc", "UPSC Civil Services · IAS", "UPSC IAS", "Government Exams", "~1,000 vacancies · 10+ lakh applicants"),
                ExamCategoryOption("gov_ssc", "SSC · CGL · CHSL · MTS · GD", "SSC Exams", "Government Exams"),
                ExamCategoryOption("gov_banking", "Banking · IBPS · SBI · RBI", "Banking", "Government Exams"),
                ExamCategoryOption("gov_railway", "Railway · RRB NTPC · Group D · ALP", "Railway RRB", "Government Exams"),
                ExamCategoryOption("gov_state_psc", "State PSC · State Civil Services", "State PSC", "Government Exams"),
                ExamCategoryOption("gov_cds_afcat", "CDS · AFCAT · Defence Officer Exams", "CDS · AFCAT", "Government Exams")
            )
        )
    )

    val allOptions: List<ExamCategoryOption> = groups.flatMap { it.options }

    fun findById(id: String?): ExamCategoryOption? =
        if (id.isNullOrBlank()) null else allOptions.firstOrNull { it.id == id }

    fun findBestMatch(query: String): ExamCategoryOption? {
        val norm = query.trim().lowercase()
        if (norm.isBlank()) return null
        return allOptions.firstOrNull {
            it.label.lowercase() == norm || it.shortLabel.lowercase() == norm
        } ?: allOptions.firstOrNull {
            it.label.lowercase().contains(norm) || it.shortLabel.lowercase().contains(norm)
        }
    }

    const val COOLDOWN_MILLIS: Long = 24L * 60L * 60L * 1000L

    fun remainingCooldownHours(lastUpdatedMillis: Long, nowMillis: Long = System.currentTimeMillis()): Int {
        if (lastUpdatedMillis <= 0L) return 0
        val elapsed = nowMillis - lastUpdatedMillis
        if (elapsed >= COOLDOWN_MILLIS) return 0
        val remainingMs = COOLDOWN_MILLIS - elapsed
        return ((remainingMs + 3_599_999L) / 3_600_000L).toInt().coerceAtLeast(1)
    }
}
