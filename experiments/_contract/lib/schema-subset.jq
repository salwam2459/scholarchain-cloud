# schema-subset.jq - a strict interpreter for the subset of JSON Schema 2020-12 used by the
# ScholarChain experiment schemas. Owner: experiment-engineer (experiments/**).
#
# Supported keywords: $ref (local "#/$defs/<name>" only), type (single string), const, enum,
# pattern, minLength, maxLength, minimum, maximum, required, properties,
# additionalProperties (false only), items (single schema), minItems, maxItems, uniqueItems,
# allOf, if/then. Any other keyword in a schema node is an error (fail closed), so the schema file
# can never silently promise a rule that this interpreter does not enforce.
#
# Usage: <value> | sc_errors($root; $schema; $path) emits one error string per violation.
# Compatible with jq 1.6 and later.

def sc_known_keywords:
  ["$schema", "$id", "$comment", "$ref", "$defs", "title", "description", "examples",
   "type", "const", "enum", "pattern", "minLength", "maxLength", "minimum", "maximum",
   "required", "properties", "additionalProperties", "items", "minItems", "maxItems",
   "uniqueItems", "allOf", "if", "then"];

def sc_jtype:
  if type == "number" then (if . == floor then "integer" else "number" end) else type end;

def sc_typeok($t): sc_jtype as $j | ($j == $t) or ($t == "number" and $j == "integer");

def sc_path($p):
  if ($p | length) == 0 then "$"
  else "$" + ($p | map(if type == "number" then "[\(.)]" else ".\(.)" end) | join(""))
  end;

def sc_deref($root):
  if type == "object" and has("$ref") then
    .["$ref"] as $r
    | if ($r | startswith("#/$defs/")) then
        (($root | .["$defs"] | .[$r | ltrimstr("#/$defs/")]) // error("unresolved $ref \($r)"))
        | sc_deref($root)
      else error("unsupported $ref \($r)")
      end
  else .
  end;

def sc_errors($root; $schema; $p):
  . as $v
  | ($schema | sc_deref($root)) as $s
  | ([$s | keys[] | select(. as $k | sc_known_keywords | index([$k]) | not)]) as $unknown
  | if ($unknown | length) > 0 then
      error("schema node at \(sc_path($p)) uses unsupported keywords \($unknown | join(","))")
    elif ($s | has("type")) and ($v | sc_typeok($s.type) | not) then
      "\(sc_path($p)): expected \($s.type), got \($v | sc_jtype)"
    else
      (if ($s | has("const")) and $v != $s.const then
         "\(sc_path($p)): must equal \($s.const | tojson)" else empty end),
      (if ($s | has("enum")) and (any($s.enum[]; . == $v) | not) then
         "\(sc_path($p)): must be one of \($s.enum | map(tojson) | join(", "))" else empty end),
      (if ($v | type) == "string" then
         (if ($s | has("pattern")) and ($v | test($s.pattern) | not) then
            "\(sc_path($p)): value \($v | tojson) does not match pattern \($s.pattern)" else empty end),
         (if ($s | has("minLength")) and ($v | length) < $s.minLength then
            "\(sc_path($p)): shorter than \($s.minLength) characters" else empty end),
         (if ($s | has("maxLength")) and ($v | length) > $s.maxLength then
            "\(sc_path($p)): longer than \($s.maxLength) characters" else empty end)
       else empty end),
      (if ($v | type) == "number" then
         (if ($s | has("minimum")) and $v < $s.minimum then
            "\(sc_path($p)): \($v) is below the minimum \($s.minimum)" else empty end),
         (if ($s | has("maximum")) and $v > $s.maximum then
            "\(sc_path($p)): \($v) is above the maximum \($s.maximum)" else empty end)
       else empty end),
      (if ($v | type) == "object" then
         (($s.required // [])[] | select(. as $k | $v | has($k) | not)
           | "\(sc_path($p)): missing required field \(.)"),
         (if $s.additionalProperties == false then
            ($v | keys[]) as $k
            | select(($s.properties // {}) | has($k) | not)
            | "\(sc_path($p + [$k])): unknown field"
          else empty end),
         (($s.properties // {}) | to_entries[]
           | .key as $k | .value as $ps
           | select($v | has($k))
           | $v[$k] | sc_errors($root; $ps; $p + [$k]))
       else empty end),
      (if ($v | type) == "array" then
         (if ($s | has("minItems")) and ($v | length) < $s.minItems then
            "\(sc_path($p)): fewer than \($s.minItems) items" else empty end),
         (if ($s | has("maxItems")) and ($v | length) > $s.maxItems then
            "\(sc_path($p)): more than \($s.maxItems) items" else empty end),
         (if $s.uniqueItems == true and ($v | length) != ($v | unique | length) then
            "\(sc_path($p)): items are not unique" else empty end),
         (if ($s | has("items")) then
            range(0; $v | length) as $i | $v[$i] | sc_errors($root; $s.items; $p + [$i])
          else empty end)
       else empty end),
      (if ($s | has("allOf")) then
         $s.allOf[] as $sub | $v | sc_errors($root; $sub; $p)
       else empty end),
      (if ($s | has("if")) then
         if ([$v | sc_errors($root; $s.if; $p)] | length) == 0 then
           (if ($s | has("then")) then $v | sc_errors($root; $s.then; $p) else empty end)
         else empty end
       else empty end)
    end;
