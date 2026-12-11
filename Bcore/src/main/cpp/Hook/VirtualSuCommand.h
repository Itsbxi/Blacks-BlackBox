#ifndef BLACKBOX_VIRTUAL_SU_COMMAND_H
#define BLACKBOX_VIRTUAL_SU_COMMAND_H

#include <string>
#include <vector>

namespace blackbox {
namespace virtualroot {

inline std::vector<std::string> makeSuShellArguments(const char *const argv[]) {
    std::vector<std::string> shellArguments{"sh"};
    bool userConsumed = false;

    for (int i = 1; argv != nullptr && argv[i] != nullptr; ++i) {
        const std::string argument(argv[i]);
        if (argument == "--mount-master" || argument == "-" || argument == "--") continue;
        if (argument == "-v" || argument == "-V") {
            return {"sh", "-c", "echo 'VirtualRoot su compatibility shim'"};
        }
        if (argument == "-c") {
            if (argv[i + 1] == nullptr) {
                return {"sh", "-c", "echo 'su: -c requires a command' >&2; exit 2"};
            }
            shellArguments.emplace_back("-c");
            shellArguments.emplace_back(argv[++i]);
            while (argv[++i] != nullptr) shellArguments.emplace_back(argv[i]);
            return shellArguments;
        }
        if (!argument.empty() && argument[0] == '-') {
            return {"sh", "-c", "echo 'su: unsupported option' >&2; exit 2"};
        }
        if (!userConsumed) {
            userConsumed = true;
            continue;
        }
        return {"sh", "-c", "echo 'su: command requires -c' >&2; exit 2"};
    }

    return shellArguments;
}

}
}

#endif
