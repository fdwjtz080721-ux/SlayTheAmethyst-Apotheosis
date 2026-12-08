#include <Python.h>

/*
 * CPython's official Android build provides libpython3.14.so but no
 * standalone interpreter executable. Package this tiny PIE launcher beside
 * that library so Android's ProcessBuilder can start the agent from the
 * APK's read-only nativeLibraryDir (executing from filesDir is denied on
 * modern Android versions).
 */
int main(int argc, char **argv) {
    return Py_BytesMain(argc, argv);
}
