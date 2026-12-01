(:JIQS: ShouldRun; Output="true|true|[aa]|[a][a]|XxX|[]":)
let $long := string-join((1 to 5000) ! "ab") || "b"
return string-join((
    string(matches($long, "^(a|b)+\1$")),
    string(matches($long, "^(a|b)+?\1$")),
    replace("aaaa", "(a+)\1", "[$1]"),
    replace("aaaa", "(a+?)\1", "[$1]"),
    replace("aaabxaaab", "(a)?a+?b\1", "X"),
    replace("b", "^(a?){2}b\1$", "[$1]")
), "|")
