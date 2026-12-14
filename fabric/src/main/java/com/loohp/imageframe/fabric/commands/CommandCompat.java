package com.loohp.imageframe.fabric.commands;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Provides command argument types and suggestion providers compatible with both
 * MC 26.4 ({@code StringArgument} / {@code SuggestionProviders.serverOnly}) and
 * MC 26.1.2–26.3 (raw Brigadier {@code StringArgumentType} and lambda {@code SuggestionProvider}).
 */
public final class CommandCompat {

    private static final boolean HAS_SERIALIZABLE_COMMANDS = checkSerializableCommands();

    private CommandCompat() {
    }

    private static boolean checkSerializableCommands() {
        try {
            Class.forName("net.minecraft.commands.arguments.StringArgument", false, CommandCompat.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    public static ArgumentType<String> word() {
        return HAS_SERIALIZABLE_COMMANDS ? Mc264Backend.word() : StringArgumentType.word();
    }

    public static ArgumentType<String> greedyString() {
        return HAS_SERIALIZABLE_COMMANDS ? Mc264Backend.greedyString() : StringArgumentType.greedyString();
    }

    public static SuggestionProvider<CommandSourceStack> suggest(
            Function<SuggestionsBuilder, CompletableFuture<Suggestions>> suggester) {
        if (HAS_SERIALIZABLE_COMMANDS) {
            return Mc264Backend.suggest(suggester);
        }
        return (context, builder) -> suggester.apply(builder);
    }

    private static final class Mc264Backend {

        static ArgumentType<String> word() {
            return StringArgument.word();
        }

        static ArgumentType<String> greedyString() {
            return StringArgument.greedyString();
        }

        static SuggestionProvider<CommandSourceStack> suggest(
                Function<SuggestionsBuilder, CompletableFuture<Suggestions>> suggester) {
            return SuggestionProviders.serverOnly((server, context, builder) -> suggester.apply(builder));
        }
    }
}
