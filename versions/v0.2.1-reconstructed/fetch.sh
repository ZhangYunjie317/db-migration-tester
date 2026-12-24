#!/bin/bash
set -e
cd "$(dirname "$0")"
base=https://repo.maven.apache.org/maven2
get(){ curl -fsSL --retry 2 --max-time 60 "$base/$1" -o "lib/${1##*/}"; }
get com/google/code/gson/gson/2.11.0/gson-2.11.0.jar &
get org/mybatis/mybatis/3.5.19/mybatis-3.5.19.jar &
get org/eclipse/jgit/org.eclipse.jgit/5.13.3.202401111512-r/org.eclipse.jgit-5.13.3.202401111512-r.jar &
get com/googlecode/javaewah/JavaEWAH/1.1.13/JavaEWAH-1.1.13.jar &
get org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar &
get org/slf4j/slf4j-nop/1.7.36/slf4j-nop-1.7.36.jar &
get com/github/javaparser/javaparser-core/3.25.10/javaparser-core-3.25.10.jar &
get com/h2database/h2/2.2.224/h2-2.2.224.jar &
get org/apache/pdfbox/pdfbox/2.0.32/pdfbox-2.0.32.jar &
get org/apache/pdfbox/fontbox/2.0.32/fontbox-2.0.32.jar &
get commons-logging/commons-logging/1.2/commons-logging-1.2.jar &
wait
ls -lh lib
