#include <Python.h>

#include <stdio.h>
#include <string.h>

/*
 * CommunicationMod expects a child process with stdin/stdout pipes. Android
 * only permits execve() of code shipped in the APK's nativeLibraryDir, so
 * this small PIE executable starts the packaged shared CPython runtime.
 *
 * Usage:
 *   libapotheosis_python_exec.so --python-home DIR -m sts_bridge.agent JOB
 */
int main(int argc, char **argv) {
    if (argc < 4 || strcmp(argv[1], "--python-home") != 0) {
        fprintf(stderr, "usage: %s --python-home DIR PYTHON_ARGS...\n", argv[0]);
        return 2;
    }

    const char *home = argv[2];
    const int python_argc = argc - 2;
    char **python_argv = PyMem_RawCalloc((size_t)python_argc + 1, sizeof(char *));
    if (python_argv == NULL) {
        fprintf(stderr, "could not allocate CPython argv\n");
        return 2;
    }
    python_argv[0] = "apotheosis-python";
    for (int i = 3; i < argc; ++i) {
        python_argv[i - 2] = argv[i];
    }

    PyConfig config;
    PyConfig_InitPythonConfig(&config);
    config.use_environment = 0;
    config.user_site_directory = 0;
    config.install_signal_handlers = 0;
    config.write_bytecode = 0;

    PyStatus status = PyConfig_SetBytesString(&config, &config.home, home);
    if (!PyStatus_Exception(status)) {
        status = PyConfig_SetBytesArgv(&config, python_argc, python_argv);
    }
    if (!PyStatus_Exception(status)) {
        status = PyConfig_Read(&config);
    }

    if (!PyStatus_Exception(status)) {
        const size_t home_len = strlen(home);
        const char suffix[] = "/site-packages";
        char *site_path = PyMem_RawMalloc(home_len + sizeof(suffix));
        if (site_path == NULL) {
            status = PyStatus_NoMemory();
        } else {
            memcpy(site_path, home, home_len);
            memcpy(site_path + home_len, suffix, sizeof(suffix));
            wchar_t *wide_site_path = Py_DecodeLocale(site_path, NULL);
            PyMem_RawFree(site_path);
            if (wide_site_path == NULL) {
                status = PyStatus_Error("could not decode site-packages path");
            } else {
                status = PyWideStringList_Append(&config.module_search_paths, wide_site_path);
                if (!PyStatus_Exception(status)) {
                    config.module_search_paths_set = 1;
                }
                PyMem_RawFree(wide_site_path);
            }
        }
    }

    if (!PyStatus_Exception(status)) {
        status = Py_InitializeFromConfig(&config);
    }

    if (PyStatus_Exception(status)) {
        fprintf(stderr, "CPython initialization failed: %s\n",
                status.err_msg != NULL ? status.err_msg : "unknown error");
        PyConfig_Clear(&config);
        PyMem_RawFree(python_argv);
        return 1;
    }

    PyConfig_Clear(&config);
    PyMem_RawFree(python_argv);
    return Py_RunMain();
}
