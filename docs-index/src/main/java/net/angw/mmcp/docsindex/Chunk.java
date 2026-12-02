package net.angw.mmcp.docsindex;

/**
 * One searchable piece of a docs page: a section, or part of a long section.
 *
 * @param page    page path inside the pack, without {@code .md} (e.g. {@code commands/narrate})
 * @param title   the page title (its first {@code #} heading, else the file name)
 * @param section the heading trail inside the page, joined with " › " (empty for the page's lead text)
 * @param anchor  slug of the section heading, usable as {@code docs_get}'s {@code section}
 * @param text    the markdown text of the chunk
 */
public record Chunk(String page, String title, String section, String anchor, String text) {}
