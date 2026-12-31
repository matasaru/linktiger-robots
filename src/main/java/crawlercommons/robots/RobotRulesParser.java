/**
 * Copyright 2016 Crawler-Commons
 * 
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *     http://www.apache.org/licenses/LICENSE-2.0
 * 
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package crawlercommons.robots;

import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import crawlercommons.robots.RobotRules.Mode;
import crawlercommons.utils.URLUtils;

/**
 * Robots.txt parser following RFC 9309, supporting the Sitemap and Crawl-delay
 * extensions.
 * 
 * <p>
 * This implementation retrieves a set of
 * {@link RobotRules rules} for an agent with the given name from the
 * <code>robots.txt</code> file of a given domain. The implementation follows
 * <a href="https://www.rfc-editor.org/rfc/rfc9309.html#name-access-method">RFC
 * 9309</a>. The following robots.txt extensions are supported:</p>
 * <ul>
 * <li>the <a href=
 * "https://en.wikipedia.org/wiki/Robots.txt#Crawl-delay_directive">Crawl-delay</a>
 * directive</li>
 * <li>the
 * <a href="https://www.sitemaps.org/protocol.html#submit_robots">Sitemap
 * directive</a></li>
 * </ul>
 * 
 * <p>
 * The class fulfills two tasks. The first one is the parsing of the
 * <code>robots.txt</code> file, done in
 * {@link #parseContent(String, byte[], String)}. During the parsing
 * process the parser searches for the provided agent name(s). If the parser
 * finds a matching name, the set of rules for this name is parsed and added to
 * the list of rules returned later. If another group of rules is matched in the
 * robots.txt file, also the rules of this group are added to the returned list
 * of rules. See
 * <a href="https://www.rfc-editor.org/rfc/rfc9309.html#section-2.2.1">RFC 9309,
 * section 2.2.1</a> about the merging of groups of rules.
 * </p>
 * 
 * <p>
 * Following
 * <a href="https://www.rfc-editor.org/rfc/rfc9309.html#section-2.2.1">RFC 9309,
 * section 2.2.1</a>, the user-agent name (&quot;product token&quot;) is matched
 * literally but case-insensitive over the full name.
 * </p>
 * 
 * <p>
 * All rule groups matching the agent name are followed and
 * merged into one set of rules.
 * </p>
 *
 * <p>
 * The parser always parses the entire file to select all matching rule groups,
 * and also to collect all of the sitemap directives.
 * </p>
 * 
 * <p>
 * If no rule set matches any of the provided user-agent names, or if an empty
 * collection of agent names is passed, the rule set for the <code>'*'</code>
 * agent is returned. If there is no such rule set inside the
 * <code>robots.txt</code> file, a rule set allowing all resource to be crawled
 * is returned.
 * </p>
 */
public class RobotRulesParser {
    private static final Logger LOGGER = LoggerFactory.getLogger(RobotRulesParser.class);

    private enum Directive {
        USER_AGENT,
        DISALLOW,
        ALLOW,
        CRAWL_DELAY,

        SITEMAP,

        /** lines starting with "http:" are sitemap directives */
        HTTP,

        // Line has no known directive on it.
        UNKNOWN(false, true),

        // Line has no directive on it
        MISSING(false, true);

        private final boolean prefix;
        private final boolean special;

        Directive() {
            prefix = false;
            special = false;
        }

        Directive(boolean isPrefix, boolean isSpecial) {
            prefix = isPrefix;
            special = isSpecial;
        }

        public boolean isSpecial() {
            return special;
        }

        public boolean isPrefix() {
            return prefix;
        }
    }

    private static class ParseState {
        /**
         * Flag indicating whether the given name of the agent matched.
         */
        private boolean _matchedRealName;
        /**
         * Flag that is true if not the given agent name but a wildcard matched.
         */
        private boolean _matchedWildcard;
        /**
         * Flag that is true as long as it is allowed to add rules for the given
         * agent.
         */
        private boolean _addingRules;
        /**
         * Flag that is true as it is allowed to add a Crawl-delay for the given
         * agent.
         */
        private boolean _addingCrawlDelay;
        /**
         * Flag indicating whether all consecutive agent fields has been seen.
         * It is set to false if an agent field is found and back to true if
         * something else has been found.
         */
        private boolean _finishedAgentFields;
        /**
         * Flag indicating whether the Crawl-delay was set for the given agent
         * name (false means either not set at all or set for the wildcard
         * agent).
         */
        private boolean _crawlDelaySetRealName;

        private String _url;
        private String productToken;

        private RobotRules _curRules;

        public ParseState(String url, String productToken) {
            _url = url;
            this.productToken = productToken;
            _curRules = new RobotRules();
        }

        public String getProductToken() {
            return productToken;
        }

        public boolean isMatchedRealName() {
            return _matchedRealName;
        }

        public void setMatchedRealName(boolean matchedRealName) {
            _matchedRealName = matchedRealName;
        }

        public boolean isMatchedWildcard() {
            return _matchedWildcard;
        }

        public void setMatchedWildcard(boolean matchedWildcard) {
            _matchedWildcard = matchedWildcard;
            _curRules.setMatchedWildcard(matchedWildcard);
        }

        public boolean isAddingRules() {
            return _addingRules;
        }

        public void setAddingRules(boolean addingRules) {
            _addingRules = addingRules;
        }

        public boolean isAddingCrawlDelay() {
            return _addingCrawlDelay;
        }

        public void setAddingCrawlDelay(boolean addingCrawlDelay) {
            _addingCrawlDelay = addingCrawlDelay;
        }

        public boolean isFinishedAgentFields() {
            return _finishedAgentFields;
        }

        public void setFinishedAgentFields(boolean finishedAgentFields) {
            _finishedAgentFields = finishedAgentFields;
        }

        public void clearRules() {
            _curRules.clearRules();
        }

        public void addRule(String prefix, boolean allow) {
            _curRules.addRule(prefix, allow);
        }

        /**
         * Set the Crawl-delay given the current parse state.
         * 
         * <p>
         * The <a href=
         * "https://en.wikipedia.org/wiki/Robots.txt#Crawl-delay_directive">Crawl
         * -delay</a> is not part of RFC 9309 treating it (same as the Sitemap
         * directive) as <a href=
         * "https://www.rfc-editor.org/rfc/rfc9309.html#name-other-records">other
         * records</a> and specifies: <cite>Parsing of other records MUST NOT
         * interfere with the parsing of explicitly defined records</cite>.
         * </p>
         * 
         * This methods sets the Crawl-delay in the robots rules
         * ({@link RobotRules#setCrawlDelay(long)})
         * <ul>
         * <li>always if the given agent name was matched in the current
         * group</li>
         * <li>for wildcard agent groups, only if the crawl-delay wasn't already
         * defined for the given agent</li>
         * </ul>
         * 
         * <p>
         * In case of a multiple defined crawl-delay, resolve the conflict and
         * override the current value if the value is shorter than the already
         * defined one. But do not override a Crawl-delay defined for a specific
         * agent by a value defined for the wildcard agent.
         * </p>
         */
        public void setCrawlDelay(long delay) {
            if (_matchedRealName) {
                // set crawl-delay for the given agent name
                if (_crawlDelaySetRealName && _addingCrawlDelay) {
                    /*
                     * Crawl-delay defined twice for the same agent or defined
                     * for more than one of multiple agent names.
                     * 
                     * Resolve conflict and select shortest Crawl-delay.
                     */
                    if (_curRules.getCrawlDelay() > delay) {
                        _curRules.setCrawlDelay(delay);
                    }
                } else {
                    _curRules.setCrawlDelay(delay);
                }
                _crawlDelaySetRealName = true;
            } else if (_curRules.getCrawlDelay() == RobotRules.UNSET_CRAWL_DELAY) {
                // not set yet
                _curRules.setCrawlDelay(delay);
            } else if (_curRules.getCrawlDelay() > delay) {
                // Crawl-delay defined twice for the wildcard agent.
                // Resolve conflict and select shortest Crawl-delay.
                _curRules.setCrawlDelay(delay);
            }
        }

        public void clearCrawlDelay() {
            _curRules.setCrawlDelay(RobotRules.UNSET_CRAWL_DELAY);
        }

        public RobotRules getRobotRules() {
            return _curRules;
        }

        public String getUrl() {
            return _url;
        }

        public void addSitemap(String sitemap) {
            _curRules.addSitemap(sitemap);
        }
    }

    private record Token(Directive directive, String data) {}

    private static Map<String, Directive> DIRECTIVE_PREFIX = new HashMap<String, Directive>();

    /**
     * Node of the directive-prefix trie used by {@link #tokenize(String)} to
     * look up the directive at the start of a robots.txt line without scanning
     * every known prefix. Each node represents the prefix spelled out by the
     * path from the root; {@link #directive} is non-{@code null} if a known
     * directive prefix ends at this node.
     */
    private static final class DirectiveTrieNode {
        private final Map<Character, DirectiveTrieNode> children = new HashMap<>();
        private Directive directive;
    }

    private static final DirectiveTrieNode DIRECTIVE_TRIE = new DirectiveTrieNode();

    static {
        for (Directive directive : Directive.values()) {
            if (!directive.isSpecial()) {
                String prefix = directive.name().toLowerCase(Locale.ROOT).replaceAll("_", "-");
                DIRECTIVE_PREFIX.put(prefix, directive);
            }
        }

        DIRECTIVE_PREFIX.put("useragent", Directive.USER_AGENT);
        DIRECTIVE_PREFIX.put("useg-agent", Directive.USER_AGENT);
        DIRECTIVE_PREFIX.put("ser-agent", Directive.USER_AGENT);
        DIRECTIVE_PREFIX.put("users-agent", Directive.USER_AGENT);
        DIRECTIVE_PREFIX.put("user agent", Directive.USER_AGENT);
        DIRECTIVE_PREFIX.put("user-agnet", Directive.USER_AGENT);
        DIRECTIVE_PREFIX.put("user-agents", Directive.USER_AGENT);

        DIRECTIVE_PREFIX.put("desallow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("dissallow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("dissalow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("disalow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("dssalow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("dsallow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("diasllow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("disallaw", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("diallow", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("disallows", Directive.DISALLOW);
        DIRECTIVE_PREFIX.put("disllow", Directive.DISALLOW);

        DIRECTIVE_PREFIX.put("crawl delay", Directive.CRAWL_DELAY);
        DIRECTIVE_PREFIX.put("clawl-delay", Directive.CRAWL_DELAY);
        DIRECTIVE_PREFIX.put("craw-delay", Directive.CRAWL_DELAY);
        DIRECTIVE_PREFIX.put("crawl-deley", Directive.CRAWL_DELAY);

        DIRECTIVE_PREFIX.put("sitemaps", Directive.SITEMAP);

        DIRECTIVE_PREFIX.put("https", Directive.HTTP);

        // Build the lookup trie from the (already lower-cased) directive prefixes.
        for (Map.Entry<String, Directive> entry : DIRECTIVE_PREFIX.entrySet()) {
            String prefix = entry.getKey();
            DirectiveTrieNode node = DIRECTIVE_TRIE;
            for (int i = 0; i < prefix.length(); i++) {
                node = node.children.computeIfAbsent(prefix.charAt(i), c -> new DirectiveTrieNode());
            }
            node.directive = entry.getValue();
        }
    }

    // separator is either one or more spaces/tabs, or a colon
    private static final Pattern COLON_DIRECTIVE_DELIMITER = Pattern.compile("[ \t]*:[ \t]*(.*)");
    private static final Pattern BLANK_DIRECTIVE_DELIMITER = Pattern.compile("[ \t]+(.*)");

    // match the rest of the directive, up until whitespace or colon
    private static final Pattern DIRECTIVE_SUFFIX_PATTERN = Pattern.compile("[^: \t]+(.*)");

    /**
     * Figure out directive on line of text from robots.txt file. We assume the
     * line has been lower-cased
     * 
     * @param line
     * @return robot command found on line
     */
    private static Token tokenize(String line) {
        String lowerLine = line.toLowerCase(Locale.ROOT);

        /*
         * Walk the directive-prefix trie along the characters of the line. For
         * every known directive prefix ending on the path, check whether the
         * remainder of the line forms a valid directive (correct separator).
         * The prefixes are visited in order of increasing length; at most one
         * of them can be followed by a valid separator, so the first match is
         * returned. This avoids scanning every known prefix for each line.
         */
        DirectiveTrieNode node = DIRECTIVE_TRIE;
        for (int i = 0; i < lowerLine.length(); i++) {
            node = node.children.get(lowerLine.charAt(i));
            if (node == null) {
                break;
            }
            if (node.directive != null) {
                Token token = matchDirective(line, node.directive, i + 1);
                if (token != null) {
                    return token;
                }
            }
        }

        Matcher m = COLON_DIRECTIVE_DELIMITER.matcher(lowerLine);
        if (m.matches()) {
            return new Token(Directive.UNKNOWN, line);
        } else {
            return new Token(Directive.MISSING, line);
        }
    }

    /**
     * Check whether a directive prefix found at the start of a line is followed
     * by a valid separator and, if so, build the corresponding
     * {@link Token}.
     *
     * @param line
     *            the original (not lower-cased) robots.txt line
     * @param directive
     *            the directive whose prefix matched the start of the line
     * @param prefixLength
     *            the length of the matched prefix
     * @return the parsed token, or {@code null} if the prefix is not followed by
     *         a valid separator (e.g. the prefix is only part of a longer word)
     */
    private static Token matchDirective(String line, Directive directive, int prefixLength) {
        String dataPortion = line.substring(prefixLength);

        if (directive.isPrefix()) {
            Matcher m = DIRECTIVE_SUFFIX_PATTERN.matcher(dataPortion);
            if (m.matches()) {
                dataPortion = m.group(1);
            } else {
                return null;
            }
        }

        Matcher m = COLON_DIRECTIVE_DELIMITER.matcher(dataPortion);
        if (!m.matches()) {
            m = BLANK_DIRECTIVE_DELIMITER.matcher(dataPortion);
        }

        if (m.matches()) {
            return new Token(directive, m.group(1).trim());
        }
        return null;
    }

    /**
     * Parse the robots.txt file in <i>content</i>, and return rules appropriate
     * for processing paths by <i>userAgent</i>.
     * 
     * @param url
     *            URL that robots.txt content was fetched from. A complete and
     *            valid URL (e.g., https://example.com/robots.txt) is expected.
     *            Used to resolve relative sitemap URLs and for
     *            logging/reporting purposes.
     * @param content
     *            raw bytes from the site's robots.txt file
     * @param productToken
     *            crawler name, used to select rules from the
     *            robots.txt file by matching the name against the user-agent
     *            lines in the robots.txt file. Robot names should be single
     *            token names, without version or other parts. Names must be
     *            lower-case, as the user-agent line is also converted to
     *            lower-case for matching. If the collection is empty, the rules
     *            for the wildcard user-agent (<code>*</code>) are selected. The
     *            wildcard user-agent name should not be contained in
     *            <i>robotNames</i>.
     * @return robot rules.
     */
    public RobotRules parseContent(String url, byte[] content, String productToken) {

        // If there's nothing there, treat it like we have no restrictions.
        if ((content == null) || (content.length == 0)) {
            return new RobotRules(Mode.ALLOW_ALL);
        }

        if (productToken == null || productToken.isEmpty()) {
            productToken = "*";
        }
        productToken = productToken.toLowerCase(Locale.ROOT);

        int bytesLen = content.length;
        int offset = 0;

        /*
         * RFC 9309 requires that is "UTF-8 encoded" (<a href=
         * "https://www.rfc-editor.org/rfc/rfc9309.html#name-access-method"> RFC
         * 9309, section 2.3 Access Method</a>), but
         * "Implementors MAY bridge encoding mismatches if they detect that the robots.txt file is not UTF-8 encoded."
         * (<a href=
         * "https://www.rfc-editor.org/rfc/rfc9309.html#name-the-allow-and-disallow-line"
         * > RFC 9309, section 2.2.2. The "Allow" and "Disallow" Lines</a>)
         */
        Charset encoding = StandardCharsets.UTF_8;

        // Check for a UTF-8 BOM at the beginning (EF BB BF)
        if ((bytesLen >= 3) && (content[0] == (byte) 0xEF) && (content[1] == (byte) 0xBB) && (content[2] == (byte) 0xBF)) {
            offset = 3;
            bytesLen -= 3;
            encoding = StandardCharsets.UTF_8;
        }
        // Check for UTF-16LE BOM at the beginning (FF FE)
        else if ((bytesLen >= 2) && (content[0] == (byte) 0xFF) && (content[1] == (byte) 0xFE)) {
            offset = 2;
            bytesLen -= 2;
            encoding = StandardCharsets.UTF_16LE;
        }
        // Check for UTF-16BE BOM at the beginning (FE FF)
        else if ((bytesLen >= 2) && (content[0] == (byte) 0xFE) && (content[1] == (byte) 0xFF)) {
            offset = 2;
            bytesLen -= 2;
            encoding = StandardCharsets.UTF_16BE;
        }

        String contentAsStr;
        contentAsStr = new String(content, offset, bytesLen, encoding);

        // Break on anything that might be used as a line ending. Since
        // tokenizer doesn't return empty tokens, a \r\n sequence still
        // works since it looks like an empty string between the \r and \n.
        StringTokenizer lineParser = new StringTokenizer(contentAsStr, "\n\r\u0085\u2028\u2029");
        ParseState parseState = new ParseState(url, productToken);

        while (lineParser.hasMoreTokens()) {
            String line = lineParser.nextToken();

            // trim out comments and whitespace
            int hashPos = line.indexOf("#");
            if (hashPos >= 0) {
                line = line.substring(0, hashPos);
            }

            line = line.trim();
            if (line.length() == 0) {
                continue;
            }

            Token token = tokenize(line);
            switch (token.directive()) {
                case USER_AGENT:
                handleUserAgent(parseState, token);
                    break;

                case DISALLOW:
                parseState.setFinishedAgentFields(true);
                handleDisallow(parseState, token);
                    break;

                case ALLOW:
                parseState.setFinishedAgentFields(true);
                handleAllow(parseState, token);
                    break;

                case CRAWL_DELAY:
                handleCrawlDelay(parseState, token);
                parseState.setAddingCrawlDelay(false);
                    break;

                case SITEMAP:
                handleSitemap(parseState, token);
                    break;

                case HTTP:
                handleHttp(parseState, token);
                    break;

                case UNKNOWN:
                    LOGGER.info("Unknown directive in robots.txt file: {}", line);
                    break;

                case MISSING:
                    LOGGER.info("Unknown line in robots.txt file (size {}): {}", content.length, line);
                    break;
            }
        }

        RobotRules result = parseState.getRobotRules();
        result.sortRules();
        return result;
    }

    /**
     * Handle the user-agent: directive
     * 
     * @param state
     *            current parsing state
     * @param token
     *            data for directive
     */
    private void handleUserAgent(ParseState state, Token token) {
        // If we are adding rules, and had already finished reading user agent
        // fields, then we are in a new section, hence stop adding rules.
        if (state.isAddingRules() && state.isFinishedAgentFields()) {
            state.setAddingRules(false);
            state.setAddingCrawlDelay(false);
        }

        // Clearly we've encountered a new user agent directive, hence we need to start
        // processing until we are finished.
        state.setFinishedAgentFields(false);

        String productToken = state.getProductToken();

        String agentName = token.data().trim().toLowerCase(Locale.ROOT);
        if (agentName.isEmpty()) {
            // Ignore empty names
        } else if (agentName.equals("*") && !state.isMatchedRealName()) {
            state.setMatchedWildcard(true);
            state.setAddingRules(true);
            state.setAddingCrawlDelay(true);
        } else if (agentName.contains(productToken)) {
            if (state.isMatchedWildcard()) {
                // Clear rules, Crawl-delay and per-group extensions of the
                // wildcard user-agent found before the non-wildcard
                // user-agent match.
                state.clearRules();
                state.clearCrawlDelay();
            }
            state.setMatchedRealName(true);
            state.setAddingRules(true);
            state.setAddingCrawlDelay(true);
            state.setMatchedWildcard(false);
        }
    }

    /**
     * Add any uniform rules to clean up path directives
     * <ul>
     * <li>trim leading and trailing white space and control characters not
     * handled by the tokenizer</li>
     * <li>properly percent-encode all characters where necessary</li>
     * <li>but make sure that characters with special semantics for path
     * matching (asterisk <code>*</code>, slash <code>/</code>, dollar
     * <code>$</code>, etc.) are left as is (do not decode if percent-encoded).
     * </ul>
     * 
     * This method uses {@link RobotRules#escapePath(String, boolean[])}
     * to normalize the URL path before matching against allow/disallow rules.
     * 
     * @param path
     * @return clean and encoded path
     */
    private String normalizePathDirective(String path) {
        return RobotRules.escapePath(path.trim(), null);
    }

    /**
     * Handle the disallow: directive
     * 
     * @param state
     *            current parsing state
     * @param token
     *            data for directive
     */
    private void handleDisallow(ParseState state, Token token) {
        if (!state.isAddingRules()) {
            return;
        }

        String path = normalizePathDirective(token.data());
        if (path.length() == 0) {
            /*
             * "Disallow: <nothing>" meant "allow all" in the 1996 REP RFC draft
             * because there was no "Allow" directive.
             *
             * RFC 9309 allows empty patterns in the formal syntax
             * (https://www.rfc-editor.org/rfc/rfc9309.html#section-2.2). No
             * specific handling of empty patterns is defined, as shortest
             * pattern they are matched with lowest priority.
             *
             * Adding an extra rule with an empty pattern would have no effect,
             * because an "allow all" with lowest priority means "allow
             * everything else" which is the default anyway. So, we ignore the
             * empty disallow statement.
             */
        } else {
            state.addRule(path, false);
        }
    }

    /**
     * Handle the allow: directive
     * 
     * @param state
     *            current parsing state
     * @param token
     *            data for directive
     */
    private void handleAllow(ParseState state, Token token) {
        if (!state.isAddingRules()) {
            return;
        }

        String path = normalizePathDirective(token.data());
        if (path.length() == 0) {
            /*
             * Allow: <nothing> => allow all.
             *
             * See handleDisallow(...): We ignore the empty allow statement.
             */
        } else {
            state.addRule(path, true);
        }
    }

    /**
     * Handle the crawl-delay: directive
     * 
     * @param state
     *            current parsing state
     * @param token
     *            data for directive
     */
    private void handleCrawlDelay(ParseState state, Token token) {
        if (!state.isAddingCrawlDelay()) {
            return;
        }

        String delayString = token.data();
        if (delayString.length() > 0) {
            try {
                // Some sites use values like 0.5 for the delay.
                if (delayString.indexOf('.') != -1) {
                    double delayValue = Double.parseDouble(delayString) * 1000.0;
                    state.setCrawlDelay(Math.round(delayValue));
                } else {
                    // seconds to milliseconds
                    long delayValue = Integer.parseInt(delayString) * 1000L;
                    state.setCrawlDelay(delayValue);
                }
            } catch (Exception e) {
                LOGGER.info("Error parsing robots rules - can't decode crawl delay: {}", delayString);
            }
        }

        state.setAddingCrawlDelay(false);
    }

    /**
     * Handle the sitemap: directive
     * 
     * @param state
     *            current parsing state
     * @param token
     *            data for directive
     */
    private void handleSitemap(ParseState state, Token token) {

        String sitemap = token.data();
        try {
            URL sitemapUrl = resolveUrl(state, sitemap);
            String hostname = sitemapUrl.getHost();
            if ((hostname != null) && (hostname.length() > 0)) {
                state.addSitemap(sitemapUrl.toExternalForm());
            }
        } catch (Exception e) {
            LOGGER.info("Invalid URL with sitemap directive:  {}", sitemap);
        }
    }

    /**
     * Resolve a URL found in a robots.txt directive against the URL of the
     * robots.txt file. If the robots.txt URL is not valid, the URL is parsed
     * without resolution.
     *
     * @param state
     *            current parsing state
     * @param url
     *            (relative) URL found in a robots.txt directive
     * @return the resolved URL
     * @throws Exception
     *             if the URL is not valid
     */
    private static URL resolveUrl(ParseState state, String url) throws Exception {
        URL base = null;
        try {
            base = new URI(state.getUrl()).toURL();
        } catch (IllegalArgumentException | MalformedURLException | URISyntaxException e) {
            // must try without base URL
        }
        return URLUtils.resolve(base, url);
    }

    /**
     * Handle a line that starts with http: and contains "sitemap", which we
     * treat as a missing sitemap: xxx directive.
     * 
     * @param state
     *            current parsing state
     * @param token
     *            data for directive
     */
    private void handleHttp(ParseState state, Token token) {
        String urlFragment = token.data();
        if (urlFragment.contains("sitemap")) {
            Token fixedToken = new Token(Directive.SITEMAP, "http:" + token.data());
            handleSitemap(state, fixedToken);
        } else {
            LOGGER.info("Found raw non-sitemap URL: http:{}", urlFragment);
        }
    }
}
