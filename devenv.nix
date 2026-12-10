{
  pkgs,
  lib,
  config,
  inputs,
  ...
}:

{
 # https://devenv.sh/packages/
  # node runs the ClojureScript tests.
  packages = [ pkgs.git pkgs.nodejs ];

  # https://devenv.sh/languages/
  # JDK 25 only for libpetri, the oracle of the differential tests (:oracle).
  # `enable` puts the JDK on PATH and sets JAVA_HOME.
  languages.java.enable = true;
  languages.java.jdk.package = pkgs.jdk25;
  languages.java.lsp.enable = false; # skip jdt-language-server; this is a Clojure project
  languages.clojure.enable = true;
}
