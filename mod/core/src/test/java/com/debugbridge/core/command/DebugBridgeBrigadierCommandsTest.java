package com.debugbridge.core.command;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import java.util.List;
import org.junit.jupiter.api.Test;

class DebugBridgeBrigadierCommandsTest {

    @Test
    void parsesAllDebugBridgeFormsWithZeroUnparsedCharactersAndProvidesSuggestions() throws Exception {
        CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
        DebugBridgeBrigadierCommands.register(dispatcher, () -> null);

        for (String validCmd : List.of(
                "debugbridge",
                "debugbridge help",
                "debugbridge status",
                "debugbridge pair imf.chenweikeng.com 7K9P-2X",
                "debugbridge pair localhost:12022 7K9P-2X",
                "debugbridge pair https://imf.chenweikeng.com/ 7K9P-2X",
                "debugbridge connect debugger.example.com ABCD-1234",
                "debugbridge disconnect",
                "debugbridge disconnect all",
                "debugbridge disconnect imf.chenweikeng.com")) {
            ParseResults<Object> parse = dispatcher.parse(validCmd, new Object());
            assertTrue(parse.getExceptions().isEmpty(), "Expected no syntax errors for: " + validCmd);
            assertFalse(parse.getReader().canRead(), "Expected 0 unparsed (red) trailing chars for: " + validCmd);
            assertNotNull(parse.getContext().getCommand(), "Expected executable command node for: " + validCmd);
        }

        // Verify pair parses into two distinct highlighted argument ranges (<endpoint> and <code>)
        ParseResults<Object> pairParse = dispatcher.parse("debugbridge pair imf.chenweikeng.com 7K9P-2X", new Object());
        assertEquals(2, pairParse.getContext().getArguments().size());
        assertEquals(
                "imf.chenweikeng.com",
                pairParse.getContext().getArguments().get("endpoint").getResult());
        assertEquals(
                "7K9P-2X", pairParse.getContext().getArguments().get("code").getResult());

        // Verify Tab completion suggests subcommands under "debugbridge "
        ParseResults<Object> subParse = dispatcher.parse("debugbridge ", new Object());
        Suggestions subSuggestions =
                dispatcher.getCompletionSuggestions(subParse).get();
        List<String> subTexts =
                subSuggestions.getList().stream().map(Suggestion::getText).toList();
        assertTrue(subTexts.containsAll(List.of("pair", "status", "disconnect", "help")));

        // Verify Tab completion suggests "all" under "debugbridge disconnect "
        ParseResults<Object> discParse = dispatcher.parse("debugbridge disconnect ", new Object());
        Suggestions discSuggestions =
                dispatcher.getCompletionSuggestions(discParse).get();
        assertTrue(discSuggestions.getList().stream()
                .map(Suggestion::getText)
                .toList()
                .contains("all"));
    }
}
