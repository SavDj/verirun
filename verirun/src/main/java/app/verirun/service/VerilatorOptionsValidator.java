package app.verirun.service;

import app.verirun.dto.VerilatorOptions;
import app.verirun.exception.SecurityPolicyViolationException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class VerilatorOptionsValidator {

    private static final int MAX_ENTRIES = 32;
    private static final int MAX_ENTRY_LENGTH = 128;
    private static final Pattern DEFINE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(=[A-Za-z0-9_.'-]+)?");
    private static final Pattern WARNING = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final Pattern PLUSARG = Pattern.compile("\\+[\\x21-\\x7e]+");
    private static final Map<String, Set<String>> FLAG_VALUES = Map.of(
            "--x-assign", Set.of("0", "1", "fast", "unique"),
            "--x-initial", Set.of("0", "fast", "unique")
    );

    public void validate(VerilatorOptions options) {
        if (!nonBlank(options.includes()).isEmpty()) {
            throw new SecurityPolicyViolationException("Include paths are not supported");
        }
        if (options.traceDepth() < 0 || options.traceDepth() > 10) {
            throw new SecurityPolicyViolationException("Trace depth must be between 0 and 10");
        }
        if (options.parallelJobs() < 1 || options.parallelJobs() > 16) {
            throw new SecurityPolicyViolationException("Parallel jobs must be between 1 and 16");
        }

        for (String define : checkedEntries(options.defines(), "defines")) {
            if (!DEFINE.matcher(define).matches()) {
                throw new SecurityPolicyViolationException("Unsupported define");
            }
        }
        for (String warning : checkedEntries(options.warningsOff(), "warningsOff")) {
            if (!WARNING.matcher(warning).matches()) {
                throw new SecurityPolicyViolationException("Unsupported warning name");
            }
        }
        for (String argument : checkedEntries(options.simArgs(), "simArgs")) {
            if (!PLUSARG.matcher(argument).matches() || argument.equals("+verilator") || argument.startsWith("+verilator+")) {
                throw new SecurityPolicyViolationException("Unsupported simulation argument");
            }
        }
        validateExtraFlags(checkedEntries(options.extraFlags(), "extraFlags"));
    }

    private void validateExtraFlags(List<String> flags) {
        for (int index = 0; index < flags.size(); index++) {
            String flag = flags.get(index);
            Set<String> values = FLAG_VALUES.get(flag);
            if (values != null) {
                index++;
                if (index == flags.size() || !values.contains(flags.get(index))) {
                    throw new SecurityPolicyViolationException("Unsupported value for " + flag);
                }
            } else if (!flag.startsWith("-Wno-") || !WARNING.matcher(flag.substring("-Wno-".length())).matches()) {
                throw new SecurityPolicyViolationException("Unsupported Verilator option");
            }
        }
    }

    private List<String> checkedEntries(List<String> values, String name) {
        List<String> entries = nonBlank(values);
        if (entries.size() > MAX_ENTRIES) {
            throw new SecurityPolicyViolationException(name + " may contain at most " + MAX_ENTRIES + " entries");
        }
        if (entries.stream().anyMatch(entry -> entry.length() > MAX_ENTRY_LENGTH)) {
            throw new SecurityPolicyViolationException(name + " entries may contain at most " + MAX_ENTRY_LENGTH + " characters");
        }
        return entries;
    }

    private static List<String> nonBlank(List<String> values) {
        return values.stream().filter(value -> !value.isBlank()).toList();
    }
}
