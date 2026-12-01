/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Contributor acknowledgements are maintained in the CONTRIBUTORS file at the project root.
 */
package org.rumbledb.runtime.functions.strings;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import lombok.Getter;

import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.InvalidRegexFlagException;
import org.rumbledb.exceptions.InvalidRegexPatternException;

public final class RegexPatternUtils {

    static final String MULTILINE_START_ANCHOR = "(?:\\A|(?<=\\n)(?!\\z))";
    static final String MULTILINE_END_ANCHOR = "(?:(?=\\n)|(?<!\\n)\\z)";

    private static final Pattern XML_WHITESPACE_PATTERN = Pattern.compile("[\\t\\n\\r ]+");

    // XML 1.0 (Fifth Edition), productions [4] NameStartChar and [4a] NameChar.
    private static final String XML_NAME_START_CHARACTERS = ":A-Z_a-z"
            + "\\x{C0}-\\x{D6}\\x{D8}-\\x{F6}\\x{F8}-\\x{2FF}"
            + "\\x{370}-\\x{37D}\\x{37F}-\\x{1FFF}\\x{200C}-\\x{200D}"
            + "\\x{2070}-\\x{218F}\\x{2C00}-\\x{2FEF}\\x{3001}-\\x{D7FF}"
            + "\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFFD}\\x{10000}-\\x{EFFFF}";
    private static final String XML_NAME_CHARACTERS =
            XML_NAME_START_CHARACTERS + "\\-.0-9\\x{B7}\\x{300}-\\x{36F}\\x{203F}-\\x{2040}";

    private RegexPatternUtils() {}

    public static CompiledRegex compileRegex(String pattern, String flagsString, ExceptionMetadata metadata) {
        return compileRegex(pattern, flagsString, metadata, "1.1");
    }

    public static CompiledRegex compileRegex(
            String pattern, String flagsString, ExceptionMetadata metadata, String xsdVersion) {
        boolean quote = false;
        boolean ignoreWhitespace = false;
        boolean multiline = false;
        int flags = 0;
        if (flagsString != null) {
            for (char flag : flagsString.toCharArray()) {
                switch (flag) {
                    case 'i':
                        flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                        break;
                    case 'm':
                        multiline = true;
                        break;
                    case 's':
                        flags |= Pattern.DOTALL;
                        break;
                    case 'x':
                        ignoreWhitespace = true;
                        break;
                    case 'q':
                        quote = true;
                        break;
                    default:
                        throw new InvalidRegexFlagException("Invalid regular expression flag: " + flag, metadata);
                }
            }
        }
        if (ignoreWhitespace && !quote) {
            pattern = removePatternWhitespace(pattern);
        }
        validateXQueryRegex(pattern, quote, metadata);
        if (!quote && "1.0".equals(xsdVersion)) {
            validateXsd10Classes(pattern, metadata);
        }
        if (quote) {
            pattern = Pattern.quote(pattern);
        }
        if (!quote) {
            boolean caseInsensitive = (flags & Pattern.CASE_INSENSITIVE) != 0;
            if (caseInsensitive || pattern.contains("-[") || pattern.contains("&&")) {
                pattern = rewritePattern(pattern, caseInsensitive);
            }
            if (caseInsensitive) {
                flags &= ~(Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            }
            pattern = translateAnchorsAndWildcard(pattern, multiline, (flags & Pattern.DOTALL) != 0);
            pattern = translateUnicodeBlockEscapes(pattern);
            pattern = translateCharacterClassEscapes(pattern);
        }
        try {
            return new CompiledRegex(Pattern.compile(pattern, flags), quote, pattern);
        } catch (PatternSyntaxException e) {
            throw new InvalidRegexPatternException(e.getDescription(), metadata);
        }
    }

    public static boolean containsMatch(CompiledRegex regex, String input) {
        XPathBackreferenceMatcher matcher = regex.backreferenceMatcher();
        return matcher == null ? regex.getPattern().matcher(input).find() : matcher.find(input, 0) != null;
    }

    /** XPath's non-multiline '$' matches only the end, whereas Java also accepts a final line terminator. */
    private static void validateXsd10Classes(String pattern, ExceptionMetadata metadata) {
        for (int i = 0; i < pattern.length(); i++) {
            if (pattern.charAt(i) == '\\') {
                i++;
                continue;
            }
            if (pattern.charAt(i) != '[') {
                continue;
            }
            int index = i + 1;
            if (index < pattern.length() && pattern.charAt(index) == '^') {
                index++;
            }
            int start = index;
            while (index < pattern.length() && pattern.charAt(index) != ']') {
                if (pattern.charAt(index) == '-' && index + 1 < pattern.length() && pattern.charAt(index + 1) == '[') {
                    break;
                }
                if (pattern.charAt(index) == '-'
                        && index != start
                        && index + 1 < pattern.length()
                        && pattern.charAt(index + 1) != ']') {
                    throw new InvalidRegexPatternException(
                            "Unescaped interior hyphen in XSD 1.0 character class", metadata);
                }
                ClassToken left = readClassToken(pattern, index, index == start);
                index = left.nextIndex;
                if (index + 1 < pattern.length()
                        && pattern.charAt(index) == '-'
                        && pattern.charAt(index + 1) != '['
                        && pattern.charAt(index + 1) != ']') {
                    ClassToken right = readClassToken(pattern, index + 1, false);
                    if (isSingleCharacterToken(left) && isSingleCharacterToken(right)) {
                        index = right.nextIndex;
                    }
                }
            }
            // Leave nested subtraction classes to the outer scan.
            i = index;
        }
    }

    private static boolean isSingleCharacterToken(ClassToken token) {
        return token.isLiteral
                || (token.text.length() == 2
                        && token.text.charAt(0) == '\\'
                        && "sSiIcCdDwWpP".indexOf(token.text.charAt(1)) < 0);
    }

    private static String translateAnchorsAndWildcard(String pattern, boolean multiline, boolean dotAll) {
        StringBuilder result = new StringBuilder(pattern.length());
        int classDepth = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '\\' && i + 1 < pattern.length()) {
                result.append(current).append(pattern.charAt(++i));
                continue;
            }
            if (current == '[') {
                classDepth++;
            } else if (current == ']') {
                classDepth--;
            }
            if (classDepth != 0) {
                result.append(current);
                continue;
            }
            // XPath multiline anchors recognize LF only and skip the position after a final LF.
            switch (current) {
                case '^' -> result.append(multiline ? MULTILINE_START_ANCHOR : "\\A");
                case '$' -> result.append(multiline ? MULTILINE_END_ANCHOR : "\\z");
                case '.' -> result.append(dotAll ? "." : "[^\\n\\r]");
                default -> result.append(current);
            }
        }
        return result.toString();
    }

    private static void validateXQueryRegex(String pattern, boolean quote, ExceptionMetadata metadata) {
        if (quote) {
            return;
        }

        int nextCaptureGroupNumber = 1;
        Deque<GroupContext> openGroups = new ArrayDeque<>();
        boolean previousWasAtom = false;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '[') {
                i = skipCharacterClass(pattern, i, metadata);
                previousWasAtom = true;
                continue;
            }
            if (current == '\\') {
                if (i + 1 >= pattern.length()) {
                    throw new InvalidRegexPatternException("Trailing unescaped backslash", metadata);
                }
                char next = pattern.charAt(i + 1);
                if (Character.isDigit(next)) {
                    int end = i + 1;
                    while (end < pattern.length() && Character.isDigit(pattern.charAt(end))) {
                        end++;
                    }
                    validateBackReference(
                            pattern.substring(i, end),
                            pattern.substring(i + 1, end),
                            openGroups,
                            nextCaptureGroupNumber,
                            metadata);
                    i = end - 1;
                    previousWasAtom = true;
                    continue;
                }
                if (next == 'p' || next == 'P') {
                    if (i + 2 >= pattern.length() || pattern.charAt(i + 2) != '{') {
                        throw new InvalidRegexPatternException(
                                "Invalid Unicode category or block escape \\" + next, metadata);
                    }
                    int end = skipUnicodeEscape(pattern, i);
                    if (pattern.charAt(end) != '}') {
                        throw new InvalidRegexPatternException(
                                "Unterminated Unicode category or block escape", metadata);
                    }
                    i = end;
                    previousWasAtom = true;
                    continue;
                }
                if (!isLegalRegexEscape(next)) {
                    throw new InvalidRegexPatternException("Invalid regular expression escape \\" + next, metadata);
                }
                i++;
                previousWasAtom = true;
                continue;
            }
            if (current == '(') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '?') {
                    if (i + 2 >= pattern.length() || pattern.charAt(i + 2) != ':') {
                        throw new InvalidRegexPatternException("Invalid group syntax starting with '(?'", metadata);
                    }
                    openGroups.push(GroupContext.nonCapturingGroup());
                    i += 2;
                } else {
                    openGroups.push(new GroupContext(nextCaptureGroupNumber));
                    nextCaptureGroupNumber++;
                }
                previousWasAtom = false;
                continue;
            }
            if (current == ')') {
                if (!openGroups.isEmpty()) {
                    openGroups.pop();
                }
                previousWasAtom = true;
                continue;
            }
            if (current == '|') {
                previousWasAtom = false;
                continue;
            }
            if (current == ']') {
                throw new InvalidRegexPatternException("Unmatched ']' outside a character class", metadata);
            }
            if (current == '?' || current == '*' || current == '+') {
                if (!previousWasAtom) {
                    throw new InvalidRegexPatternException(
                            "Quantifier '" + current + "' with no preceding atom", metadata);
                }
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '?') {
                    i++;
                }
                previousWasAtom = false;
                continue;
            }
            if (current == '{') {
                int j = i + 1;
                int digitsBeforeComma = 0;
                while (j < pattern.length() && Character.isDigit(pattern.charAt(j))) {
                    j++;
                    digitsBeforeComma++;
                }
                if (digitsBeforeComma == 0) {
                    throw new InvalidRegexPatternException("Invalid quantifier '{...}'", metadata);
                }
                if (j < pattern.length() && pattern.charAt(j) == ',') {
                    j++;
                    while (j < pattern.length() && Character.isDigit(pattern.charAt(j))) {
                        j++;
                    }
                }
                if (j >= pattern.length() || pattern.charAt(j) != '}') {
                    throw new InvalidRegexPatternException("Unterminated quantifier '{...}'", metadata);
                }
                if (!previousWasAtom) {
                    throw new InvalidRegexPatternException("Quantifier '{...}' with no preceding atom", metadata);
                }
                i = j;
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '?') {
                    i++;
                }
                previousWasAtom = false;
                continue;
            }
            previousWasAtom = true;
        }
    }

    /**
     * Legal escapes per F&amp;O 3.1 &sect;5.6.1 / XSD Part 2 Appendix F: SingleCharEsc
     * ({@code n r t \ | . ? * + ( ) { } - [ ] ^ $}) union MultiCharEsc ({@code s S i I c C d D w W}).
     * {@code \p{...}}/{@code \P{...}} and digit back-references are validated separately by their callers.
     */
    private static boolean isLegalRegexEscape(char c) {
        switch (c) {
            case 'n':
            case 'r':
            case 't':
            case '\\':
            case '|':
            case '.':
            case '?':
            case '*':
            case '+':
            case '(':
            case ')':
            case '{':
            case '}':
            case '-':
            case '[':
            case ']':
            case '^':
            case '$':
            case 's':
            case 'S':
            case 'i':
            case 'I':
            case 'c':
            case 'C':
            case 'd':
            case 'D':
            case 'w':
            case 'W':
                return true;
            default:
                return false;
        }
    }

    private static void validateBackReference(
            String token,
            String groupNumberText,
            Deque<GroupContext> openGroups,
            int nextCaptureGroupNumber,
            ExceptionMetadata metadata) {
        if (groupNumberText.isEmpty() || groupNumberText.charAt(0) == '0') {
            throw new InvalidRegexPatternException("Invalid back-reference " + token, metadata);
        }

        int longestExistingPrefixLength =
                findLongestExistingBackReferencePrefixLength(groupNumberText, nextCaptureGroupNumber);
        if (longestExistingPrefixLength == 0) {
            throw new InvalidRegexPatternException("Invalid back-reference " + token, metadata);
        }
        int referencedGroupNumber = Integer.parseInt(groupNumberText.substring(0, longestExistingPrefixLength));

        for (GroupContext groupContext : openGroups) {
            if (groupContext.isCapturing() && groupContext.getNumber() == referencedGroupNumber) {
                throw new InvalidRegexPatternException("Invalid back-reference " + token, metadata);
            }
        }
    }

    private static int findLongestExistingBackReferencePrefixLength(
            String groupNumberText, int nextCaptureGroupNumber) {
        int maxExistingGroupNumber = nextCaptureGroupNumber - 1;
        int referencedGroupNumber = 0;
        int longestExistingPrefixLength = 0;
        for (int i = 0; i < groupNumberText.length(); i++) {
            int digit = Character.digit(groupNumberText.charAt(i), 10);
            if (referencedGroupNumber > (maxExistingGroupNumber - digit) / 10) {
                break;
            }
            referencedGroupNumber = referencedGroupNumber * 10 + digit;
            if (referencedGroupNumber >= nextCaptureGroupNumber) {
                break;
            }
            longestExistingPrefixLength = i + 1;
        }
        return longestExistingPrefixLength;
    }

    public static boolean matchesEmptyString(Pattern pattern) {
        return hasZeroLengthMatch(pattern, "")
                || hasZeroLengthMatch(pattern, "a")
                || hasZeroLengthMatch(pattern, "\n")
                || hasZeroLengthMatch(pattern, "a\nb")
                || matchesEmptyStringWithoutLineAnchors(pattern);
    }

    private static boolean hasZeroLengthMatch(Pattern pattern, String input) {
        Matcher matcher = pattern.matcher(input);
        while (matcher.find()) {
            if (matcher.start() == matcher.end()) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesEmptyStringWithoutLineAnchors(Pattern pattern) {
        String source = pattern.pattern();
        if (source.startsWith("^")) {
            source = source.substring(1);
        }
        if (source.endsWith("$")) {
            source = source.substring(0, source.length() - 1);
        }
        if (source.equals(pattern.pattern())) {
            return false;
        }
        try {
            return Pattern.compile(source, pattern.flags()).matcher("").matches();
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    // XPath's x flag preserves whitespace in character classes and gives '#' no special meaning.
    private static String removePatternWhitespace(String pattern) {
        StringBuilder result = new StringBuilder(pattern.length());
        int classDepth = 0;
        boolean escaped = false;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (classDepth == 0 && (current == ' ' || current == '\t' || current == '\n' || current == '\r')) {
                continue;
            }
            result.append(current);
            if (escaped) {
                escaped = false;
            } else if (current == '\\') {
                escaped = true;
            } else if (current == '[') {
                classDepth++;
            } else if (current == ']') {
                classDepth--;
            }
        }
        return result.toString();
    }

    public static String[] tokenizeOnXmlWhitespace(String input) {
        String[] result = XML_WHITESPACE_PATTERN.split(input, 0);
        if (result.length != 0 && result[0].isEmpty()) {
            String[] trimmed = new String[result.length - 1];
            System.arraycopy(result, 1, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return result;
    }

    public static String[] tokenize(String input, Pattern pattern) {
        if (input.isEmpty()) {
            return new String[0];
        }

        List<String> tokens = new ArrayList<>();
        Matcher matcher = pattern.matcher(input);
        int lastEnd = 0;
        while (matcher.find()) {
            tokens.add(input.substring(lastEnd, matcher.start()));
            lastEnd = matcher.end();
        }
        tokens.add(input.substring(lastEnd));
        return tokens.toArray(new String[0]);
    }

    /**
     * XPath/XSD regex uses the "Is" prefix exclusively for Unicode block names (F&amp;O 3.1
     * &sect;5.6.1.5, e.g. \p{IsBasicLatin}), whereas java.util.regex reserves "Is" for scripts and
     * binary properties and requires the "In" prefix for blocks (e.g. \p{InBasicLatin}). Translate
     * every \p{Is...}/\P{Is...} escape accordingly before compiling with Pattern.compile.
     */
    static String translateUnicodeBlockEscapes(String pattern) {
        StringBuilder result = new StringBuilder(pattern.length());
        int i = 0;
        while (i < pattern.length()) {
            char current = pattern.charAt(i);
            if (current == '\\'
                    && i + 2 < pattern.length()
                    && (pattern.charAt(i + 1) == 'p' || pattern.charAt(i + 1) == 'P')
                    && pattern.charAt(i + 2) == '{') {
                int end = pattern.indexOf('}', i + 3);
                if (end < 0) {
                    result.append(current);
                    i++;
                    continue;
                }
                String name = pattern.substring(i + 3, end);
                result.append(pattern, i, i + 3);
                if ("IsPrivateUse".equals(name)) {
                    result.append("Co");
                } else if (name.startsWith("Is") && name.length() > 2) {
                    result.append("In").append(name, 2, name.length());
                } else {
                    result.append(name);
                }
                result.append('}');
                i = end + 1;
                continue;
            }
            result.append(current);
            i++;
            if (current == '\\' && i < pattern.length()) {
                result.append(pattern.charAt(i++));
            }
        }
        return result.toString();
    }

    /**
     * Expands XSD name, digit, and word escapes to Java character classes, including inside another class.
     * Run after validation and class/case rewriting so generated ranges retain their XML meaning.
     */
    private static String translateCharacterClassEscapes(String pattern) {
        StringBuilder result = new StringBuilder(pattern.length());
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current != '\\' || i + 1 >= pattern.length()) {
                result.append(current);
                continue;
            }
            char next = pattern.charAt(++i);
            switch (next) {
                case 'd':
                    result.append("\\p{Nd}");
                    break;
                case 'D':
                    result.append("\\P{Nd}");
                    break;
                case 'w':
                    // XSD's word characters exclude punctuation, separators, and other characters.
                    result.append("[^\\p{P}\\p{Z}\\p{C}]");
                    break;
                case 'W':
                    result.append("[\\p{P}\\p{Z}\\p{C}]");
                    break;
                case 'i':
                case 'I':
                case 'c':
                case 'C':
                    result.append(next == 'I' || next == 'C' ? "[^" : "[");
                    result.append(next == 'i' || next == 'I' ? XML_NAME_START_CHARACTERS : XML_NAME_CHARACTERS);
                    result.append(']');
                    break;
                default:
                    // Consume the whole escape, especially literal backslashes in \\i and \\c.
                    result.append(current).append(next);
                    break;
            }
        }
        return result.toString();
    }

    private static String rewritePattern(String pattern, boolean caseInsensitive) {
        StringBuilder result = new StringBuilder(pattern.length());
        int nextCaptureGroupNumber = 1;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '\\' && i + 1 < pattern.length()) {
                if (caseInsensitive && Character.isDigit(pattern.charAt(i + 1))) {
                    int end = i + 1;
                    while (end < pattern.length() && Character.isDigit(pattern.charAt(end))) {
                        end++;
                    }
                    int prefixLength = findLongestExistingBackReferencePrefixLength(
                            pattern.substring(i + 1, end), nextCaptureGroupNumber);
                    // Scope case folding to the reference so Unicode categories keep their meaning.
                    // Any remaining digits stay outside the group to preserve quantifier binding.
                    result.append("(?iu:")
                            .append(pattern, i, i + 1 + prefixLength)
                            .append(')');
                    i += prefixLength;
                    continue;
                }
                EscapedToken escapedToken = readEscapedToken(pattern, i);
                result.append(escapedToken.text);
                i = escapedToken.endIndex;
                continue;
            }
            if (current == '[') {
                ClassRewriteResult classResult = rewriteCharacterClass(pattern, i, caseInsensitive);
                result.append(classResult.rewrittenClass);
                i = classResult.endIndex;
                continue;
            }
            if (caseInsensitive
                    && Character.isHighSurrogate(current)
                    && i + 1 < pattern.length()
                    && Character.isLowSurrogate(pattern.charAt(i + 1))) {
                int codePoint = Character.toCodePoint(current, pattern.charAt(i + 1));
                result.append(expandLiteralCodePoint(codePoint));
                i++;
                continue;
            }
            if (caseInsensitive && hasCaseVariant(current)) {
                result.append(expandLiteralCodePoint(current));
                continue;
            }
            if (current == '(' && (i + 1 >= pattern.length() || pattern.charAt(i + 1) != '?')) {
                nextCaptureGroupNumber++;
            }
            result.append(current);
        }
        return result.toString();
    }

    private static ClassRewriteResult rewriteCharacterClass(String pattern, int startIndex, boolean caseInsensitive) {
        StringBuilder result = new StringBuilder();
        result.append('[');
        int index = startIndex + 1;
        if (index < pattern.length() && pattern.charAt(index) == '^') {
            result.append('^');
            index++;
        }

        boolean firstToken = true;
        while (index < pattern.length()) {
            if (pattern.charAt(index) == ']' && !firstToken) {
                result.append(']');
                return new ClassRewriteResult(result.toString(), index);
            }

            if (!firstToken
                    && pattern.charAt(index) == '-'
                    && index + 1 < pattern.length()
                    && pattern.charAt(index + 1) == '[') {
                ClassRewriteResult nestedClass = rewriteCharacterClass(pattern, index + 1, caseInsensitive);
                // Keep each operand grouped: A - B becomes A intersect complement(B),
                // including when A or B is negated or B itself contains subtraction.
                String subtraction = "[" + result + "]&&[^" + nestedClass.rewrittenClass + "]]";
                return new ClassRewriteResult(subtraction, nestedClass.endIndex + 1);
            }

            ClassToken token = readClassToken(pattern, index, firstToken);
            index = token.nextIndex;
            firstToken = false;

            if (index + 1 < pattern.length() && pattern.charAt(index) == '-' && pattern.charAt(index + 1) != '[') {
                ClassToken rightToken = readClassToken(pattern, index + 1, false);
                if (isRange(token, rightToken, pattern, index + 1)) {
                    String range = caseInsensitive
                            ? expandRange(token.codePoint, rightToken.codePoint)
                            : token.text + "-" + rightToken.text;
                    result.append(range.replace("&", "\\&"));
                    index = rightToken.nextIndex;
                    continue;
                }
            }

            // Java treats a pair of ampersands as intersection inside a character class.
            result.append((caseInsensitive ? expandSimpleToken(token) : token.text).replace("&", "\\&"));
        }

        return new ClassRewriteResult(result.toString(), pattern.length() - 1);
    }

    private static boolean isRange(ClassToken left, ClassToken right, String pattern, int rightStartIndex) {
        if (!left.isLiteral || !right.isLiteral) {
            return false;
        }
        if (left.text.length() != 1 || right.text.length() != 1) {
            return false;
        }
        if (pattern.charAt(rightStartIndex - 1) != '-') {
            return false;
        }
        return right.text.charAt(0) != ']';
    }

    private static String expandSimpleToken(ClassToken token) {
        if (!token.isLiteral || token.text.length() != 1) {
            return token.text;
        }
        char current = token.text.charAt(0);
        if (!hasCaseVariant(current)) {
            return token.text;
        }
        return expandLiteralCodePoint(current);
    }

    private static String expandRange(int left, int right) {
        StringBuilder result = new StringBuilder();
        if (left > right) {
            result.appendCodePoint(left).append('-').appendCodePoint(right);
            appendSpecialCaseClosure(result, left, right);
            return result.toString();
        }
        if (isAsciiUppercase(left) && isAsciiUppercase(right)) {
            result.append(new StringBuilder()
                    .appendCodePoint(left)
                    .append('-')
                    .appendCodePoint(right)
                    .appendCodePoint(toAsciiLower(left))
                    .append('-')
                    .appendCodePoint(toAsciiLower(right)));
            appendSpecialCaseClosure(result, left, right);
            return result.toString();
        }
        if (isAsciiLowercase(left) && isAsciiLowercase(right)) {
            result.append(new StringBuilder()
                    .appendCodePoint(left)
                    .append('-')
                    .appendCodePoint(right)
                    .appendCodePoint(toAsciiUpper(left))
                    .append('-')
                    .appendCodePoint(toAsciiUpper(right)));
            appendSpecialCaseClosure(result, left, right);
            return result.toString();
        }
        int lowerLeft = Character.toLowerCase(left);
        int lowerRight = Character.toLowerCase(right);
        if ((lowerLeft != left || lowerRight != right) && lowerLeft <= lowerRight) {
            result.append(new StringBuilder()
                    .appendCodePoint(left)
                    .append('-')
                    .appendCodePoint(right)
                    .appendCodePoint(lowerLeft)
                    .append('-')
                    .appendCodePoint(lowerRight));
            appendSpecialCaseClosure(result, left, right);
            return result.toString();
        }
        int upperLeft = Character.toUpperCase(left);
        int upperRight = Character.toUpperCase(right);
        if ((upperLeft != left || upperRight != right) && upperLeft <= upperRight) {
            result.append(new StringBuilder()
                    .appendCodePoint(left)
                    .append('-')
                    .appendCodePoint(right)
                    .appendCodePoint(upperLeft)
                    .append('-')
                    .appendCodePoint(upperRight));
            appendSpecialCaseClosure(result, left, right);
            return result.toString();
        }
        result.appendCodePoint(left).append('-').appendCodePoint(right);
        appendSpecialCaseClosure(result, left, right);
        return result.toString();
    }

    private static String expandLiteralCodePoint(int codePoint) {
        int lower = Character.toLowerCase(codePoint);
        int upper = Character.toUpperCase(codePoint);
        if (lower == upper) {
            return new StringBuilder().appendCodePoint(codePoint).toString();
        }
        StringBuilder result =
                new StringBuilder().append('[').appendCodePoint(lower).appendCodePoint(upper);
        appendLiteralSpecialCaseClosure(result, codePoint);
        return result.append(']').toString();
    }

    private static boolean hasCaseVariant(int codePoint) {
        return Character.toLowerCase(codePoint) != Character.toUpperCase(codePoint);
    }

    private static ClassToken readClassToken(String pattern, int startIndex, boolean firstToken) {
        char current = pattern.charAt(startIndex);
        if ((current == ']' || current == '-') && firstToken) {
            return new ClassToken(String.valueOf(current), true, current, startIndex + 1);
        }
        if (current == '\\' && startIndex + 1 < pattern.length()) {
            EscapedToken escapedToken = readEscapedToken(pattern, startIndex);
            return new ClassToken(escapedToken.text, false, -1, escapedToken.endIndex + 1);
        }
        return new ClassToken(String.valueOf(current), true, current, startIndex + 1);
    }

    private static EscapedToken readEscapedToken(String pattern, int startIndex) {
        if (startIndex + 2 < pattern.length()
                && (pattern.charAt(startIndex + 1) == 'p' || pattern.charAt(startIndex + 1) == 'P')
                && pattern.charAt(startIndex + 2) == '{') {
            int endIndex = skipUnicodeEscape(pattern, startIndex);
            return new EscapedToken(pattern.substring(startIndex, endIndex + 1), endIndex);
        }
        return new EscapedToken(pattern.substring(startIndex, startIndex + 2), startIndex + 1);
    }

    private static void appendSpecialCaseClosure(StringBuilder result, int left, int right) {
        appendSpecialCaseCodePoint(result, left, right, 0x212A, 'K', 'k');
        appendSpecialCaseCodePoint(result, left, right, 0x017F, 'S', 's');
    }

    private static void appendLiteralSpecialCaseClosure(StringBuilder result, int codePoint) {
        appendLiteralSpecialCaseCodePoint(result, codePoint, 0x212A, 'K', 'k');
        appendLiteralSpecialCaseCodePoint(result, codePoint, 0x017F, 'S', 's');
    }

    private static void appendSpecialCaseCodePoint(
            StringBuilder result, int left, int right, int specialCodePoint, int upperEquivalent, int lowerEquivalent) {
        if (withinRange(upperEquivalent, left, right) || withinRange(lowerEquivalent, left, right)) {
            result.appendCodePoint(specialCodePoint);
        }
    }

    private static void appendLiteralSpecialCaseCodePoint(
            StringBuilder result, int codePoint, int specialCodePoint, int upperEquivalent, int lowerEquivalent) {
        if (codePoint == upperEquivalent || codePoint == lowerEquivalent || codePoint == specialCodePoint) {
            result.appendCodePoint(specialCodePoint);
        }
    }

    private static boolean withinRange(int codePoint, int left, int right) {
        return codePoint >= Math.min(left, right) && codePoint <= Math.max(left, right);
    }

    private static int skipUnicodeEscape(String pattern, int startIndex) {
        int index = startIndex + 3;
        while (index < pattern.length() && pattern.charAt(index) != '}') {
            index++;
        }
        return Math.min(index, pattern.length() - 1);
    }

    /**
     * Parses a {@code charClassExpr} per XSD Appendix F: {@code charGroup ::= posCharGroup | negCharGroup |
     * charClassSub}, {@code charClassSub ::= (posCharGroup|negCharGroup) '-' charClassExpr}. A {@code '['}
     * inside the class body has no legal role except opening the trailing subtraction's nested class,
     * immediately after a {@code '-'} that isn't itself the class's leading literal dash.
     */
    private static int skipCharacterClass(String pattern, int startIndex, ExceptionMetadata metadata) {
        int index = startIndex + 1;
        if (index < pattern.length() && pattern.charAt(index) == '^') {
            index++;
        }
        int contentStart = index;
        boolean previousWasSingleChar = false;
        while (index < pattern.length()) {
            char current = pattern.charAt(index);
            if (current == '\\') {
                if (index + 1 >= pattern.length()) {
                    return index;
                }
                char next = pattern.charAt(index + 1);
                if (next == 'p' || next == 'P') {
                    if (index + 2 >= pattern.length() || pattern.charAt(index + 2) != '{') {
                        throw new InvalidRegexPatternException(
                                "Invalid Unicode category or block escape \\" + next + " in character class", metadata);
                    }
                    int end = skipUnicodeEscape(pattern, index);
                    if (pattern.charAt(end) != '}') {
                        throw new InvalidRegexPatternException(
                                "Unterminated Unicode category or block escape in character class", metadata);
                    }
                    index = end;
                    previousWasSingleChar = false;
                } else if (!isLegalRegexEscape(next)) {
                    throw new InvalidRegexPatternException(
                            "Invalid regular expression escape \\" + next + " in character class", metadata);
                } else {
                    previousWasSingleChar = "sSiIcCdDwW".indexOf(next) < 0;
                    index++;
                }
            } else if (current == '-' && index + 1 < pattern.length() && pattern.charAt(index + 1) == '[') {
                if (index == contentStart) {
                    throw new InvalidRegexPatternException("Invalid character class subtraction", metadata);
                }
                int nestedEnd = skipCharacterClass(pattern, index + 1, metadata);
                if (nestedEnd + 1 >= pattern.length() || pattern.charAt(nestedEnd + 1) != ']') {
                    throw new InvalidRegexPatternException(
                            "Character class subtraction must be the last element of the class", metadata);
                }
                return nestedEnd + 1;
            } else if (current == '[') {
                throw new InvalidRegexPatternException("Invalid nested '[' in character class", metadata);
            } else if (current == ']') {
                if (index == contentStart) {
                    throw new InvalidRegexPatternException("Empty character class", metadata);
                }
                // XSD Appendix F: ']' is not a valid character range on its own (unlike '-', it has no
                // "literal at the start of the group" exception), so it always closes the class here.
                return index;
            } else {
                if (current == '-'
                        && previousWasSingleChar
                        && index + 2 < pattern.length()
                        && pattern.charAt(index + 1) == '\\'
                        && "sSiIcCdDwWpP".indexOf(pattern.charAt(index + 2)) >= 0) {
                    throw new InvalidRegexPatternException(
                            "A character range cannot end with a character class escape", metadata);
                }
                previousWasSingleChar = current != '-';
            }
            index++;
        }
        return pattern.length() - 1;
    }

    private static boolean isAsciiUppercase(int codePoint) {
        return codePoint >= 'A' && codePoint <= 'Z';
    }

    private static boolean isAsciiLowercase(int codePoint) {
        return codePoint >= 'a' && codePoint <= 'z';
    }

    private static int toAsciiLower(int codePoint) {
        return codePoint + ('a' - 'A');
    }

    private static int toAsciiUpper(int codePoint) {
        return codePoint - ('a' - 'A');
    }

    @Getter
    public static final class CompiledRegex {
        private final Pattern pattern;
        private final boolean quote;
        private final String effectivePattern;

        private CompiledRegex(Pattern pattern, boolean quote, String effectivePattern) {
            this.pattern = pattern;
            this.quote = quote;
            this.effectivePattern = effectivePattern;
        }

        XPathBackreferenceMatcher backreferenceMatcher() {
            return !this.quote && XPathBackreferenceMatcher.hasBackreference(this.effectivePattern)
                    ? new XPathBackreferenceMatcher(this.pattern)
                    : null;
        }
    }

    private static final class ClassRewriteResult {
        private final String rewrittenClass;
        private final int endIndex;

        private ClassRewriteResult(String rewrittenClass, int endIndex) {
            this.rewrittenClass = rewrittenClass;
            this.endIndex = endIndex;
        }
    }

    private static final class ClassToken {
        private final String text;
        private final boolean isLiteral;
        private final int codePoint;
        private final int nextIndex;

        private ClassToken(String text, boolean isLiteral, int codePoint, int nextIndex) {
            this.text = text;
            this.isLiteral = isLiteral;
            this.codePoint = codePoint;
            this.nextIndex = nextIndex;
        }
    }

    private static final class EscapedToken {
        private final String text;
        private final int endIndex;

        private EscapedToken(String text, int endIndex) {
            this.text = text;
            this.endIndex = endIndex;
        }
    }

    private static final class GroupContext {
        private final boolean capturing;
        private final int number;

        private GroupContext(boolean capturing, int number) {
            this.capturing = capturing;
            this.number = number;
        }

        private GroupContext(int number) {
            this(true, number);
        }

        private static GroupContext nonCapturingGroup() {
            return new GroupContext(false, -1);
        }

        private boolean isCapturing() {
            return this.capturing;
        }

        private int getNumber() {
            return this.number;
        }
    }
}
