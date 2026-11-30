# shellcheck shell=bash
# aws_ops <clase> [args]: corre una clase de tools/aws-ops con `java -cp` (el classpath lo resuelve Maven una vez).
# No exec:java: adentro del classloader de Maven, el SDK de AWS pierde clases que carga tarde (NoClassDefFoundError de
# SdkDiagnostics al armar una excepcion). Se incluye con `source`.
aws_ops() {
  local cls=$1; shift
  local cp_file=tools/aws-ops/target/classpath.txt
  if [[ ! -s "$cp_file" || tools/aws-ops/pom.xml -nt "$cp_file" ]]; then
    ./mvnw -q -B -o -pl tools/aws-ops dependency:build-classpath -Dmdep.outputFile="$PWD/$cp_file" >/dev/null
  fi
  local sep=":"; [[ "${OS:-}" == Windows_NT ]] && sep=";"
  "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "tools/aws-ops/target/classes$sep$(cat "$cp_file")" "dev.miniswitch.awsops.$cls" "$@"
}
