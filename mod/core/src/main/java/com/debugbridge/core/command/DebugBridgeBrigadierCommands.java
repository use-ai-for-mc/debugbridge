package com.debugbridge.core.command;

import com.debugbridge.core.lifecycle.AbstractDebugBridgeMod;
import com.debugbridge.core.remote.RemoteBridgeClient;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Registers the client-side {@code /debugbridge} command tree into Minecraft's
 * {@link CommandDispatcher} across all Minecraft versions without requiring Fabric API.
 *
 * <p>Registering into {@code ClientPacketListener#getCommands()} gives full Brigadier
 * syntax highlighting (no red unknown-command text in {@code ChatScreen}), inline
 * {@code <endpoint> <code>} argument hints, and Tab completion.
 */
public final class DebugBridgeBrigadierCommands {

    private DebugBridgeBrigadierCommands() {}

    /**
     * Client-only Brigadier argument type that consumes a single non-whitespace token,
     * allowing unquoted host:port, domain names, URLs, and hyphenated pairing codes.
     */
    public static final class NonWhitespaceArgumentType implements ArgumentType<String> {
        private static final NonWhitespaceArgumentType INSTANCE = new NonWhitespaceArgumentType();
        private static final Collection<String> EXAMPLES = List.of("imf.chenweikeng.com", "localhost:12022", "7K9P-2X");

        public static NonWhitespaceArgumentType token() {
            return INSTANCE;
        }

        public static String getString(CommandContext<?> context, String name) {
            return context.getArgument(name, String.class);
        }

        @Override
        public String parse(StringReader reader) throws CommandSyntaxException {
            int start = reader.getCursor();
            while (reader.canRead() && !Character.isWhitespace(reader.peek())) {
                reader.skip();
            }
            if (reader.getCursor() == start) {
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS
                        .dispatcherExpectedArgumentSeparator()
                        .createWithContext(reader);
            }
            return reader.getString().substring(start, reader.getCursor());
        }

        @Override
        public Collection<String> getExamples() {
            return EXAMPLES;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void register(CommandDispatcher<?> rawDispatcher, Supplier<? extends AbstractDebugBridgeMod> modRef) {
        if (rawDispatcher == null) {
            return;
        }
        CommandDispatcher<Object> dispatcher = (CommandDispatcher) rawDispatcher;
        dispatcher.register(buildRoot(modRef));
    }

    public static <S> LiteralArgumentBuilder<S> buildRoot(Supplier<? extends AbstractDebugBridgeMod> modRef) {
        return LiteralArgumentBuilder.<S>literal("debugbridge")
                .executes(ctx -> dispatch(modRef, "debugbridge"))
                .then(LiteralArgumentBuilder.<S>literal("help").executes(ctx -> dispatch(modRef, "debugbridge help")))
                .then(LiteralArgumentBuilder.<S>literal("status")
                        .executes(ctx -> dispatch(modRef, "debugbridge status")))
                .then(buildPairBranch("pair", modRef))
                .then(buildPairBranch("connect", modRef))
                .then(LiteralArgumentBuilder.<S>literal("disconnect")
                        .executes(ctx -> dispatch(modRef, "debugbridge disconnect"))
                        .then(RequiredArgumentBuilder.<S, String>argument("endpoint", NonWhitespaceArgumentType.token())
                                .suggests((ctx, builder) -> suggestDisconnectTargets(modRef, builder))
                                .executes(ctx -> {
                                    String endpoint = NonWhitespaceArgumentType.getString(ctx, "endpoint");
                                    return dispatch(modRef, "debugbridge disconnect " + endpoint);
                                })));
    }

    private static <S> LiteralArgumentBuilder<S> buildPairBranch(
            String literalName, Supplier<? extends AbstractDebugBridgeMod> modRef) {
        return LiteralArgumentBuilder.<S>literal(literalName)
                .then(RequiredArgumentBuilder.<S, String>argument("endpoint", NonWhitespaceArgumentType.token())
                        .then(RequiredArgumentBuilder.<S, String>argument("code", NonWhitespaceArgumentType.token())
                                .executes(ctx -> {
                                    String endpoint = NonWhitespaceArgumentType.getString(ctx, "endpoint");
                                    String code = NonWhitespaceArgumentType.getString(ctx, "code");
                                    return dispatch(modRef, "debugbridge pair " + endpoint + " " + code);
                                })));
    }

    private static int dispatch(Supplier<? extends AbstractDebugBridgeMod> modRef, String command) {
        AbstractDebugBridgeMod mod = modRef != null ? modRef.get() : null;
        if (mod != null) {
            mod.handleSlashCommand(command);
        }
        return 1;
    }

    private static CompletableFuture<Suggestions> suggestDisconnectTargets(
            Supplier<? extends AbstractDebugBridgeMod> modRef, SuggestionsBuilder builder) {
        String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
        if ("all".startsWith(remaining)) {
            builder.suggest("all");
        }
        AbstractDebugBridgeMod mod = modRef != null ? modRef.get() : null;
        if (mod != null) {
            for (RemoteBridgeClient.StatusSnapshot st : mod.listRemoteStatuses()) {
                String host = st.endpointHost();
                if (host != null
                        && !host.isBlank()
                        && host.toLowerCase(Locale.ROOT).startsWith(remaining)) {
                    builder.suggest(host);
                }
            }
        }
        return builder.buildFuture();
    }
}
