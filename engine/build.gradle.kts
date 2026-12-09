// engine/build.gradle.kts is INERT on purpose: comments only, no plugins, no configuration.
// Other builds (desktop/, ubuntu-touch/jvm/) map ':engine' to this directory as a parent project and would evaluate it.
// engine/tools/check_inert_build_script.py fails the build if this file contains anything but comments and blank lines.
