#include "Hook/VirtualSuCommand.h"

#include <cassert>
#include <initializer_list>
#include <string>
#include <vector>

static void expectArguments(
        std::initializer_list<const char *> command,
        std::initializer_list<std::string> expected) {
    std::vector<const char *> argv(command);
    argv.push_back(nullptr);
    assert(blackbox::virtualroot::makeSuShellArguments(argv.data())
            == std::vector<std::string>(expected));
}

int main() {
    expectArguments(
            {"su", "-c", "id; echo ok", "arg0"},
            {"sh", "-c", "id; echo ok", "arg0"});
    expectArguments(
            {"su", "root", "--mount-master", "-c", "id"},
            {"sh", "-c", "id"});
    expectArguments(
            {"su", "-v"},
            {"sh", "-c", "echo 'VirtualRoot su compatibility shim'"});
    expectArguments(
            {"su", "-V"},
            {"sh", "-c", "echo 'VirtualRoot su compatibility shim'"});
    expectArguments({"su"}, {"sh"});
    expectArguments(
            {"su", "--unsupported"},
            {"sh", "-c", "echo 'su: unsupported option' >&2; exit 2"});
    expectArguments(
            {"su", "-c"},
            {"sh", "-c", "echo 'su: -c requires a command' >&2; exit 2"});
    expectArguments(
            {"su", "root", "another-user"},
            {"sh", "-c", "echo 'su: command requires -c' >&2; exit 2"});
}
