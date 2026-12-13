package com.lagradost.quicknovel

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.lagradost.quicknovel.databinding.TtsOverrideImportBinding
import com.lagradost.quicknovel.databinding.TtsOverrideImportRowBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TTSOverrideImportPage(
    val view: View,
    @StringRes val title: Int,
    val back: () -> Unit,
    @StringRes val primaryLabel: Int? = null,
    val primary: (() -> Unit)? = null,
    val preview: (() -> Unit)? = null,
    val primaryEnabled: Boolean = true,
    val backEnabled: Boolean = true,
)

/** An owned editor flow: all selection and conflict changes remain in memory until Import. */
internal class TTSOverrideImporter(
    private val context: Context,
    private val store: TTSOverrideImportStore,
    private val render: (TTSOverrideImportPage) -> Unit,
    private val setPrimaryEnabled: (Boolean) -> Unit,
    private val preview: (TTSOverrideCollections, () -> Unit) -> Unit,
    private val finished: (TTSOverrideCollections?) -> Unit,
) {
    private val inflater = android.view.LayoutInflater.from(context)
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var closed = false
    private var sources = emptyList<TTSOverrideImportSource>()
    private var expected = TTSOverrideCollections()
    private var source: TTSOverrideImportSource? = null
    private var draft: TTSOverrideImportDraft? = null
    private var query = ""

    fun close() {
        closed = true; work.cancel()
    }

    fun show() {
        val fields = page()
        fields.loading.isVisible = true
        fields.description.setText(R.string.tts_import_loading)
        render(TTSOverrideImportPage(fields.root, R.string.tts_import_sources, { finished(null) }))
        work.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { store.sources() to store.current() }
                if (closed) return@launch
                sources = loaded.first
                expected = loaded.second
                showSources()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!closed) {
                    message(R.string.tts_import_failed); finished(null)
                }
            }
        }
    }

    private fun page() = TtsOverrideImportBinding.inflate(inflater)

    private fun title(item: TTSOverrideImportSource): String {
        val name =
            item.book?.title ?: context.getString(R.string.tts_import_unknown_source, item.shortId)
        return if (item.earlier) context.getString(R.string.tts_import_earlier, name) else name
    }

    private fun sourceDetails(item: TTSOverrideImportSource): String = listOfNotNull(
        item.book?.author?.takeIf { it.isNotBlank() },
        item.book?.sourceType?.takeIf { it.isNotBlank() },
        item.rules?.let {
            context.resources.getQuantityString(
                R.plurals.tts_import_rules_count,
                it.size,
                it.size
            )
        }
            ?: context.getString(R.string.tts_import_unreadable),
        item.rules?.take(3)?.joinToString(" · ") { it.find }.orEmpty().take(200)
            .takeIf { it.isNotBlank() },
        item.shortId,
    ).joinToString("\n")

    private fun showSources() {
        val fields = page()
        fields.description.setText(R.string.tts_import_sources_hint)
        fields.search.isVisible = true
        fields.search.setText(query)
        fun update() {
            fields.rows.removeAllViews()
            val found = sources.filter {
                query.isBlank() || (title(it) + "\n" + sourceDetails(it) + "\n" +
                        it.rules.orEmpty()
                            .joinToString("\n") { rule -> rule.find + " " + rule.replacement })
                    .contains(query, ignoreCase = true)
            }
            fields.empty.isVisible = found.isEmpty()
            fields.empty.setText(if (sources.isEmpty()) R.string.tts_import_no_sources else R.string.tts_import_no_matches)
            found.forEach { item ->
                TtsOverrideImportRowBinding.inflate(inflater, fields.rows, true).apply {
                    title.text = this@TTSOverrideImporter.title(item)
                    details.text = sourceDetails(item)
                    root.isEnabled = item.rules != null
                    root.alpha = if (root.isEnabled) 1f else 0.6f
                    root.setOnClickListener {
                        if (item.rules == null) return@setOnClickListener
                        if (source?.key != item.key) {
                            source = item
                            draft = TTSOverrideImportDraft(expected.local, item.rules)
                        }
                        showSelection()
                    }
                }
            }
        }
        fields.search.doAfterTextChanged { query = it.toString(); update() }
        update()
        // Returning to the editor also adopts any newer snapshot seen during review.
        render(
            TTSOverrideImportPage(
                fields.root,
                R.string.tts_import_sources,
                { finished(expected) })
        )
    }

    private fun errorText(rule: TTSWordOverride): String? = rule.validationError()?.let {
        context.getString(
            when (it) {
                TTSWordOverride.Error.EmptyFind -> R.string.tts_override_empty_find
                TTSWordOverride.Error.InvalidRegex -> R.string.tts_override_invalid_regex
                TTSWordOverride.Error.InvalidReplacement -> R.string.tts_override_invalid_replacement
            }
        )
    }

    private fun describe(rule: TTSWordOverride, importHints: Boolean = true): String =
        listOfNotNull(
            if (rule.replacement.isEmpty()) context.getString(R.string.tts_override_remove_match)
            else context.getString(R.string.tts_override_read_as, rule.replacement),
            listOf(
                context.getString(if (rule.matchUnit == TTSMatchUnit.Paragraph) R.string.tts_override_paragraph else R.string.tts_override_sentence),
                context.getString(if (rule.isRegex) R.string.tts_override_regex else R.string.tts_override_literal),
                context.getString(if (rule.caseSensitive) R.string.tts_override_case_sensitive else R.string.tts_override_ignore_case),
                context.getString(if (rule.enabled) R.string.tts_override_enabled else R.string.tts_import_disabled),
            ).joinToString(" · "),
            errorText(rule),
            if (importHints && expected.local.any {
                    equivalentTTSRule(
                        it,
                        rule
                    )
                }) context.getString(R.string.tts_import_duplicate_hint) else null,
            if (importHints && expected.global.any { it.hasSameMatch(rule) } && rule.enabled && rule.validationError() == null)
                context.getString(R.string.tts_import_global_hint) else null,
        ).joinToString("\n")

    private fun ruleRow(
        fields: TtsOverrideImportBinding,
        rule: TTSWordOverride
    ): TtsOverrideImportRowBinding =
        TtsOverrideImportRowBinding.inflate(inflater, fields.rows, true).apply {
            title.text = rule.find.ifBlank { context.getString(R.string.tts_import_invalid_title) }
            title.typeface = Typeface.MONOSPACE
            details.text = describe(rule)
        }

    private fun showSelection() {
        val state = draft ?: return
        val item = source ?: return
        val fields = page()
        fields.description.text =
            title(item) + "\n" + context.getString(R.string.tts_import_select_hint)
        fields.selectionActions.isVisible = true
        fun updateCount() {
            fields.summary.text = context.resources.getQuantityString(
                R.plurals.tts_import_selected_count,
                state.selectedCount, state.selectedCount
            )
            setPrimaryEnabled(state.selectedCount > 0)
        }

        val checks = state.source.mapIndexed { index, rule ->
            ruleRow(fields, rule).apply {
                selection.isVisible = true
                selection.isEnabled = state.isValid(index)
                selection.isChecked = state.isSelected(index)
                selection.contentDescription =
                    context.getString(R.string.tts_import_select_rule, rule.find)
                root.alpha = if (state.isValid(index)) 1f else 0.6f
                selection.setOnCheckedChangeListener { _, checked ->
                    state.select(
                        index,
                        checked
                    ); updateCount()
                }
                root.setOnClickListener { if (selection.isEnabled) selection.performClick() }
            }.selection
        }
        fields.selectAll.setOnClickListener {
            state.selectAll(); checks.forEachIndexed { i, check ->
            check.isChecked = state.isSelected(i)
        }; updateCount()
        }
        fields.clearAll.setOnClickListener {
            state.clearAll(); checks.forEach {
            it.isChecked = false
        }; updateCount()
        }
        render(
            TTSOverrideImportPage(
                fields.root, R.string.tts_import_select_rules, ::showSources,
                R.string.tts_import_review, ::showReview, primaryEnabled = state.selectedCount > 0
            )
        )
        updateCount()
    }

    private fun showReview() {
        val state = draft ?: return
        val fields = page()
        fields.description.setText(R.string.tts_import_review_hint)
        fun updateCount() {
            val review = state.review()
            fields.summary.text = context.getString(
                R.string.tts_import_summary,
                review.added,
                review.replaced,
                review.skipped
            )
            setPrimaryEnabled(review.hasChanges)
        }

        val review = state.review()
        review.conflicts.forEach { conflict ->
            val row = ruleRow(fields, conflict.imported.first())
            row.details.text = context.getString(R.string.tts_import_current) + "\n" +
                    conflict.current.joinToString("\n\n") {
                        describe(
                            it,
                            importHints = false
                        )
                    } + "\n\n" +
                    context.getString(R.string.tts_import_incoming) + "\n" + conflict.imported.joinToString(
                "\n\n"
            ) { describe(it) }
            val choices = RadioGroup(context)
            val keep = RadioButton(context).apply {
                id = View.generateViewId(); setText(R.string.tts_import_keep_current)
            }
            val replace = RadioButton(context).apply {
                id = View.generateViewId(); setText(R.string.tts_import_use_imported)
            }
            choices.addView(keep)
            choices.addView(replace)
            choices.check(if (conflict.useImported) replace.id else keep.id)
            choices.setOnCheckedChangeListener { _, id ->
                state.chooseImported(
                    conflict.group,
                    id == replace.id
                ); updateCount()
            }
            row.body.addView(choices)
        }
        state.source.forEachIndexed { i, rule ->
            if (state.isSelected(i) && review.conflicts.none {
                    it.imported.first().hasSameMatch(rule)
                }) ruleRow(fields, rule)
        }
        render(
            TTSOverrideImportPage(
                fields.root, R.string.tts_import_review, ::showSelection,
                R.string.tts_import_apply, ::commit,
                preview = { preview(expected.copy(local = state.review().local), ::showReview) },
                primaryEnabled = review.hasChanges
            )
        )
        updateCount()
    }

    private fun commit() {
        val state = draft ?: return
        val review = state.review()
        if (!review.hasChanges) return
        val fields = page()
        fields.description.setText(R.string.tts_import_saving)
        fields.loading.isVisible = true
        render(
            TTSOverrideImportPage(
                fields.root,
                R.string.tts_import_review,
                {},
                backEnabled = false
            )
        )
        work.launch {
            val result = withContext(Dispatchers.IO) { store.commit(expected, review.local) }
            if (closed) return@launch
            when (result) {
                is TTSOverrideImportCommit.Saved -> {
                    message(R.string.tts_import_copied); finished(result.collections)
                }

                is TTSOverrideImportCommit.Changed -> {
                    expected = result.collections
                    draft = TTSOverrideImportDraft(expected.local, state.source).apply {
                        state.source.indices.filter(state::isSelected).forEach { select(it, true) }
                    }
                    message(R.string.tts_import_changed)
                    showReview()
                }

                TTSOverrideImportCommit.Failed -> {
                    message(R.string.tts_import_failed); showReview()
                }
            }
        }
    }

    private fun message(@StringRes text: Int) =
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}
