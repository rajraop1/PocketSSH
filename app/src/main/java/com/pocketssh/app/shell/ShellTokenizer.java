package com.pocketssh.app.shell;

import java.util.ArrayList;
import java.util.List;

/**
 * A deliberately small shell tokenizer. It supports whitespace separation,
 * single and double quotes, and backslash escaping. It performs no expansion,
 * substitution, redirection, pipelines, or command chaining.
 */
final class ShellTokenizer {
    private ShellTokenizer() {
    }

    static List<String> tokenize(String line) throws TokenizeException {
        List<String> tokens = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        Quote quote = Quote.NONE;
        boolean escaping = false;
        boolean tokenStarted = false;

        for (int index = 0; index < line.length(); index++) {
            char value = line.charAt(index);

            if (Character.isISOControl(value) && value != '\t') {
                throw new TokenizeException("control characters are not allowed");
            }

            if (escaping) {
                token.append(value);
                tokenStarted = true;
                escaping = false;
                continue;
            }

            if (quote == Quote.SINGLE) {
                if (value == '\'') {
                    quote = Quote.NONE;
                } else {
                    token.append(value);
                }
                tokenStarted = true;
                continue;
            }

            if (quote == Quote.DOUBLE) {
                if (value == '"') {
                    quote = Quote.NONE;
                } else if (value == '\\') {
                    escaping = true;
                } else {
                    token.append(value);
                }
                tokenStarted = true;
                continue;
            }

            if (Character.isWhitespace(value)) {
                if (tokenStarted) {
                    tokens.add(token.toString());
                    token.setLength(0);
                    tokenStarted = false;
                }
            } else if (value == '\'') {
                quote = Quote.SINGLE;
                tokenStarted = true;
            } else if (value == '"') {
                quote = Quote.DOUBLE;
                tokenStarted = true;
            } else if (value == '\\') {
                escaping = true;
                tokenStarted = true;
            } else {
                token.append(value);
                tokenStarted = true;
            }
        }

        if (escaping) {
            throw new TokenizeException("trailing escape character");
        }
        if (quote != Quote.NONE) {
            throw new TokenizeException("unterminated quote");
        }
        if (tokenStarted) {
            tokens.add(token.toString());
        }
        return List.copyOf(tokens);
    }

    private enum Quote {
        NONE,
        SINGLE,
        DOUBLE
    }

    static final class TokenizeException extends Exception {
        TokenizeException(String message) {
            super(message);
        }
    }
}
