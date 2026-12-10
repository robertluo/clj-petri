{
  pkgs,
  lib,
  config,
  inputs,
  ...
}:

{
 # https://devenv.sh/packages/
  # z3 is optional at runtime; libpetri calls it for SMT verification (M4).
  packages = [ pkgs.git pkgs.z3 ];

  # https://devenv.sh/languages/
  # libpetri requires Java 25. `enable` is needed to put the JDK on PATH and
  # set JAVA_HOME; languages.clojure no longer enables it implicitly.
  languages.java.enable = true;
  languages.java.jdk.package = pkgs.jdk25;
  languages.java.lsp.enable = false; # skip jdt-language-server; this is a Clojure project
  languages.clojure.enable = true;
}
