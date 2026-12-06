#include "llama-grammar.h"

#include <fstream>
#include <iostream>
#include <iterator>
#include <string>

int main(int argc, char ** argv) {
    if (argc != 2) {
        std::cerr << "usage: reviewer_grammar_parser_test <grammar.gbnf>\n";
        return 2;
    }

    std::ifstream input(argv[1], std::ios::binary);
    if (!input) {
        std::cerr << "FAIL: cannot open extracted reviewer grammar: " << argv[1] << "\n";
        return 2;
    }

    const std::string grammar((std::istreambuf_iterator<char>(input)),
                              std::istreambuf_iterator<char>());
    if (grammar.empty()) {
        std::cerr << "FAIL: reviewer grammar is empty\n";
        return 2;
    }

    llama_grammar_parser parser(nullptr);
    if (!parser.parse(grammar.c_str())) {
        std::cerr << "FAIL: pinned llama.cpp GBNF parser rejected reviewerJsonGrammar()\n";
        return 1;
    }

    const auto root = parser.symbol_ids.find("root");
    if (root == parser.symbol_ids.end() ||
        root->second >= parser.rules.size() ||
        parser.rules[root->second].empty()) {
        std::cerr << "FAIL: grammar parsed but has no defined root rule\n";
        return 1;
    }

    std::cout << "PASS: reviewer GBNF parsed by pinned llama.cpp "
              << "revision 19cce6919992fdffd92e0ac152caaf1e2b8f254e"
              << " (rules=" << parser.rules.size()
              << ", bytes=" << grammar.size() << ")\n";
    return 0;
}
