package com.github.enerccio.renpy.outline

import com.intellij.ide.projectView.ProjectViewNestingRulesProvider

/**
 * In the Project view, a compiled script folds under its source as one node (`script.rpy` with
 * `script.rpyc` inside), as a class's files do; a `.rpyc` with no source still shows by itself.
 */
class RenpyFileNesting : ProjectViewNestingRulesProvider {
    override fun addFileNestingRules(consumer: ProjectViewNestingRulesProvider.Consumer) {
        consumer.addNestingRule(".rpy", ".rpyc")
        consumer.addNestingRule(".rpym", ".rpymc")
    }
}
