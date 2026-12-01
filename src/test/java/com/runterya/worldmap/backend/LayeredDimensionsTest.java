package com.runterya.worldmap.backend;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LayeredDimensionsTest {

    private static List<LayeredDimensions.Declaration> parse(String json) {
        return LayeredDimensions.parseDeclarations(JsonParser.parseString(json), "test.json");
    }

    @Test
    void readsPlainDimensionIds() {
        List<LayeredDimensions.Declaration> declarations = parse("""
            ["minecraft:the_nether", "terralith:caves"]
            """);

        assertEquals(2, declarations.size());
        assertEquals("minecraft:the_nether", declarations.get(0).id());
        assertNull(declarations.get(0).maxLayerY());
        assertEquals("terralith:caves", declarations.get(1).id());
    }

    @Test
    void readsObjectEntriesWithACeiling() {
        List<LayeredDimensions.Declaration> declarations = parse("""
            [{"id": "minecraft:the_nether", "max_layer_y": 120}]
            """);

        assertEquals(1, declarations.size());
        assertEquals("minecraft:the_nether", declarations.get(0).id());
        assertEquals(120, declarations.get(0).maxLayerY());
    }

    @Test
    void entryWithoutCeilingKeepsNullInsteadOfZero() {
        List<LayeredDimensions.Declaration> declarations = parse("""
            [{"id": "minecraft:the_nether"}]
            """);

        assertEquals(1, declarations.size());
        assertNull(declarations.get(0).maxLayerY());
    }

    @Test
    void skipsEntriesWithoutAStringIdButKeepsTheRest() {
        List<LayeredDimensions.Declaration> declarations = parse("""
            [{"max_layer_y": 64}, "minecraft:the_nether", 42]
            """);

        assertEquals(1, declarations.size());
        assertEquals("minecraft:the_nether", declarations.get(0).id());
    }

    @Test
    void skipsMalformedDimensionIds() {
        List<LayeredDimensions.Declaration> declarations = parse("[\"Not A Dimension\", \"minecraft:the_nether\"]");

        // Only the valid ID survives, and it keeps its namespace.
        assertEquals(1, declarations.size());
        assertEquals("minecraft:the_nether", declarations.get(0).id());
    }

    @Test
    void invalidCeilingIsDroppedNotTheEntry() {
        List<LayeredDimensions.Declaration> declarations = parse("""
            [{"id": "minecraft:the_nether", "max_layer_y": "high"}]
            """);

        assertEquals(1, declarations.size());
        assertNull(declarations.get(0).maxLayerY());
    }

    @Test
    void nonArrayJsonIsIgnored() {
        assertTrue(parse("{\"id\":\"minecraft:the_nether\"}").isEmpty());
    }

    @Test
    void emptyArrayHasNoDeclarations() {
        assertTrue(parse("[]").isEmpty());
    }
}
