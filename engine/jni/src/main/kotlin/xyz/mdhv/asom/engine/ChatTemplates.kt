package xyz.mdhv.asom.engine

/** Which template produced a prompt. */
enum class TemplateSource { GGUF_EMBEDDED, CATALOGUE_FAMILY, ROLE_JOIN }

data class RenderedPrompt(val text: String, val source: TemplateSource)

object ChatTemplates {
    const val EMBEDDED = "gguf-embedded"

    /**
     * Template selection (S2): the GGUF-embedded template; else the catalogue `chatTemplate` family name (when it names
     * a family rather than "gguf-embedded"); else a role-prefixed join. A template llama.cpp does not understand is
     * treated as absent, never as an error.
     */
    fun render(handle: ModelHandle, catalogueFamily: String?, messages: List<ChatMessage>): RenderedPrompt {
        handle.applyTemplate(null, messages, true)?.let { return RenderedPrompt(it, TemplateSource.GGUF_EMBEDDED) }
        val family = catalogueFamily?.takeIf { it.isNotBlank() && it != EMBEDDED }
        if (family != null) {
            handle.applyTemplate(family, messages, true)?.let { return RenderedPrompt(it, TemplateSource.CATALOGUE_FAMILY) }
        }
        return RenderedPrompt(roleJoin(messages), TemplateSource.ROLE_JOIN)
    }

    /** `system: ...\nuser: ...\nassistant:` (the last line is the generation prompt). */
    fun roleJoin(messages: List<ChatMessage>): String =
        messages.joinToString("") { "${it.role}: ${it.content}\n" } + "assistant:"
}
