package app.verirun.service;

import app.verirun.exception.SecurityPolicyViolationException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

@Service
public class VerilogSanitizerService {

    private static final Pattern COMMENTS_AND_STRINGS_PATTERN =
            Pattern.compile("//.*|/\\*[\\s\\S]*?\\*/|\"(?:\\\\.|[^\"\\\\])*\"");

    private static final Pattern DANGEROUS_TASKS_PATTERN =
            Pattern.compile("\\$(system|fopen|fwrite|fclose|fgetc|ungetc|fgets|fscanf|fread|fseek|ftell|rewind|fflush|ferror|feof|readmemh|readmemb)\\b");

    private static final Pattern DPI_PATTERN = Pattern.compile("\\b(?:import|export)\\s+\"DPI(?:-C)?\"");
    private static final Pattern NATIVE_TASK_PATTERN = Pattern.compile("\\$(?:c\\d*|cpure)\\b");
    private static final Pattern NATIVE_DIRECTIVE_PATTERN = Pattern.compile("`(?:systemc_\\w*|verilator_config)\\b");

    public void sanitize(String code) {
        if (code == null || code.isBlank()) return;

        if (containsIncludeDirective(code)) {
            throw new SecurityPolicyViolationException("Security Violation: Verilog `include directives are disabled to prevent Local File Inclusion (LFI).");
        }

        String nakedCode = stripCommentsAndStrings(code);

        if (DANGEROUS_TASKS_PATTERN.matcher(nakedCode).find()) {
            throw new SecurityPolicyViolationException("Security Violation: Verilog OS and Filesystem tasks ($system, $fopen, etc.) are disabled.");
        }

        String dpiCode = COMMENTS_AND_STRINGS_PATTERN.matcher(code)
                .replaceAll(match -> match.group().matches("\"DPI(?:-C)?\"") ? match.group() : " ");

        if (DPI_PATTERN.matcher(dpiCode).find() || NATIVE_TASK_PATTERN.matcher(nakedCode).find() || NATIVE_DIRECTIVE_PATTERN.matcher(nakedCode).find()) {
            throw new SecurityPolicyViolationException("Security Violation: Native-code integration (DPI-C, $c, `systemc_*, `verilator_config) is not supported.");
        }
    }

    public void sanitizeFile(Path source) throws IOException {
        sanitize(Files.readString(source));
    }

    public String stripCommentsAndStrings(String code) {
        if (code == null || code.isBlank()) return "";
        return COMMENTS_AND_STRINGS_PATTERN.matcher(code).replaceAll(" ");
    }

    private boolean containsIncludeDirective(String code) {
        boolean lineComment = false;
        boolean blockComment = false;
        boolean string = false;

        for (int i = 0; i < code.length(); i++) {
            char current = code.charAt(i);
            char next = i + 1 < code.length() ? code.charAt(i + 1) : '\0';

            if (lineComment) {
                if (current == '\n') lineComment = false;
                continue;
            }

            if (blockComment) {
                if (current == '*' && next == '/') {
                    blockComment = false;
                    i++;
                }
                continue;
            }

            if (string) {
                if (current == '\\' && i + 1 < code.length()) {
                    i++;
                } else if (current == '"') {
                    string = false;
                }
                continue;
            }

            if (current == '/' && next == '/') {
                lineComment = true;
                i++;
            } else if (current == '/' && next == '*') {
                blockComment = true;
                i++;
            } else if (current == '"') {
                string = true;
            } else if (code.startsWith("`include", i)) {
                int end = i + "`include".length();
                if (end == code.length() || !Character.isLetterOrDigit(code.charAt(end)) && code.charAt(end) != '_') {
                    return true;
                }
            }
        }

        return false;
    }
}