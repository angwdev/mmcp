package net.angw.mmcp.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class ReplyOptionsTest {
    @Test
    void takesTheChoicesOffTheLastLine() {
        ReplyOptions r = ReplyOptions.parse("¿Te refieres a Dame, la NPC de la tienda, o a darte algo?\nOpciones: Dame, la NPC | Darme algo a mí \n");
        assertEquals("¿Te refieres a Dame, la NPC de la tienda, o a darte algo?", r.text());
        assertEquals(List.of("Dame, la NPC", "Darme algo a mí"), r.options());
    }

    @Test
    void leavesTextWithoutChoicesAlone() {
        String t = "Done. Options are limited here | sorry";
        assertEquals(t, ReplyOptions.parse(t).text());
        assertEquals(List.of(), ReplyOptions.parse("Hecho.\nOptions: solo una").options());
        assertEquals("Hecho.\nOptions: solo una", ReplyOptions.parse("Hecho.\nOptions: solo una").text());
    }

    @Test
    void capsCountAndCleansBrackets() {
        ReplyOptions r = ReplyOptions.parse("Which?\n**Options:** [a] | \"b\" | c | d | e | a");
        assertEquals(List.of("a", "b", "c", "d"), r.options());
        assertEquals("Which?", r.text());
    }
}
