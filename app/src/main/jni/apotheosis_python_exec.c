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
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:main-entered argc=%d\n", argc);
    fflush(stderr);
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
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:config-created\n");
    fflush(stderr);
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
        fprintf(stderr,
                "APOTHEOSIS_EXEC_CONFIG:parse_argv=%d argc=%zd run_command=%d run_module=%d run_filename=%d site_import=%d module_paths_set=%d\\n",
                config.parse_argv, config.argv.length,
                config.run_command != NULL, config.run_module != NULL,
                config.run_filename != NULL, config.site_import,
                config.module_search_paths_set);
        fflush(stderr);
        for (Py_ssize_t i = 0; i < config.argv.length; ++i) {
            char *arg = Py_EncodeLocale(config.argv.items[i], NULL);
            fprintf(stderr, "APOTHEOSIS_EXEC_ARGV:%zd:%s\\n",
                    i, arg != NULL ? arg : "(encode-failed)");
            PyMem_RawFree(arg);
        }
        if (config.run_command != NULL) {
            char *command = Py_EncodeLocale(config.run_command, NULL);
            fprintf(stderr, "APOTHEOSIS_EXEC_COMMAND:%s\\n",
                    command != NULL ? command : "(encode-failed)");
            PyMem_RawFree(command);
        }
        fflush(stderr);
    }

    if (!PyStatus_Exception(status)) {
        /*
         * Setting module_search_paths_set disables CPython's automatic path
         * calculation. Therefore every required path must be supplied here:
         * the standard library (which contains encodings), optional native
         * extension modules, and third-party site-packages.
         */
        const char *suffixes[] = {
            "/lib/python3.14",
            "/lib/python3.14/lib-dynload",
            "/site-packages"
        };
        for (size_t i = 0; i < sizeof(suffixes) / sizeof(suffixes[0]); ++i) {
            const size_t home_len = strlen(home);
            const size_t suffix_len = strlen(suffixes[i]);
            char *path = PyMem_RawMalloc(home_len + suffix_len + 1);
            if (path == NULL) {
                status = PyStatus_NoMemory();
                break;
            }
            memcpy(path, home, home_len);
            memcpy(path + home_len, suffixes[i], suffix_len + 1);
            wchar_t *wide_path = Py_DecodeLocale(path, NULL);
            PyMem_RawFree(path);
            if (wide_path == NULL) {
                status = PyStatus_Error("could not decode CPython module search path");
                break;
            }
            status = PyWideStringList_Append(&config.module_search_paths, wide_path);
            PyMem_RawFree(wide_path);
            if (PyStatus_Exception(status)) {
                break;
            }
        }
        if (!PyStatus_Exception(status)) {
            config.module_search_paths_set = 1;
        }
    }

    if (!PyStatus_Exception(status)) {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-start\n");
        fflush(stderr);
        status = Py_InitializeFromConfig(&config);
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-returned exception=%d exit=%d func=%s error=%s\n",
                PyStatus_Exception(status) ? 1 : 0,
                PyStatus_IsExit(status) ? status.exitcode : -1,
                status.func != NULL ? status.func : "(none)",
                status.err_msg != NULL ? status.err_msg : "(none)");
        fflush(stderr);
    } else {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:pre-initialize-config-failed func=%s error=%s\n",
                status.func != NULL ? status.func : "(none)",
                status.err_msg != NULL ? status.err_msg : "(none)");
        fflush(stderr);
    }

    if (PyStatus_Exception(status)) {
        fprintf(stderr, "CPython initialization failed: %s\n",
                status.err_msg != NULL ? status.err_msg : "unknown error");
        fflush(stderr);
        PyConfig_Clear(&config);
        PyMem_RawFree(python_argv);
        return PyStatus_IsExit(status) ? status.exitcode : 1;
    }
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-complete\n");
    fflush(stderr);
    PyConfig_Clear(&config);
    PyMem_RawFree(python_argv);

    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:runmain-start\\n");
    fflush(stderr);
    const int run_main_status = Py_RunMain();
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:runmain-returned exit=%d\\n", run_main_status);
    fflush(stderr);
    return run_main_status;
}
