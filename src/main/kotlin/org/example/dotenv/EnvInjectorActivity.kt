package org.example.dotenv

import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import org.jdom.Element
import org.jetbrains.concurrency.Promise
import org.jetbrains.concurrency.resolvedPromise
import java.io.File
import javax.swing.Icon

class DotEnvTask(providerId: Key<DotEnvTask>) : BeforeRunTask<DotEnvTask>(providerId) {
    var envFilePath: String = ""
    // Храним только ключи, добавленные самим плагином в прошлый раз
    val injectedKeys: MutableSet<String> = mutableSetOf()

    init {
        isEnabled = true
    }

    override fun writeExternal(element: Element) {
        super.writeExternal(element)
        element.setAttribute("envFilePath", envFilePath)
    }

    override fun readExternal(element: Element) {
        super.readExternal(element)
        envFilePath = element.getAttributeValue("envFilePath") ?: ""
    }
}

class DotEnvBeforeRunProvider : BeforeRunTaskProvider<DotEnvTask>() {

    companion object {
        val ID: Key<DotEnvTask> = Key.create("SimpleDotEnv.BeforeRunTask")
    }

    override fun getId(): Key<DotEnvTask> = ID

    override fun getName(): String = "Load .env file"

    override fun getIcon(): Icon = AllIcons.FileTypes.Properties

    override fun getDescription(task: DotEnvTask): String {
        return if (task.envFilePath.isBlank()) "Load .env file" else "Load .env: ${task.envFilePath}"
    }

    override fun isConfigurable(): Boolean = true

    override fun createTask(runConfiguration: RunConfiguration): DotEnvTask {
        val task = DotEnvTask(ID)
        val basePath = runConfiguration.project.basePath
        if (basePath != null) {
            task.envFilePath = File(basePath, ".env").absolutePath
        }
        return task
    }

    override fun configureTask(
        context: DataContext,
        configuration: RunConfiguration,
        task: DotEnvTask
    ): Promise<Boolean> {
        val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
            .withTitle("Select .env File")
            .withShowHiddenFiles(true)

        val initialFile = task.envFilePath.takeIf { it.isNotBlank() }
            ?.let { LocalFileSystem.getInstance().findFileByPath(it) }

        val chosen = FileChooser.chooseFile(descriptor, configuration.project, initialFile)
            ?: return resolvedPromise(false)
        task.envFilePath = chosen.path
        return resolvedPromise(true)
    }

    override fun executeTask(
        context: DataContext,
        configuration: RunConfiguration,
        env: ExecutionEnvironment,
        task: DotEnvTask
    ): Boolean {
        val path = task.envFilePath.takeIf { it.isNotBlank() } ?: return true
        val envFile = File(path)
        val parsed = if (envFile.exists() && envFile.isFile) parseDotEnv(envFile) else emptyMap()

        injectEnvs(configuration, task, parsed)
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectEnvs(target: Any, task: DotEnvTask, newVars: Map<String, String>) {
        val clazz = target.javaClass

        // Вариант 1: методы getEnvs() / setEnvs(Map)
        val getEnvs = clazz.methods.firstOrNull { it.name == "getEnvs" && it.parameterCount == 0 }
        val setEnvs = clazz.methods.firstOrNull { it.name == "setEnvs" && it.parameterCount == 1 }
        if (getEnvs != null && setEnvs != null) {
            val current = (getEnvs.invoke(target) as? Map<String, String>)?.toMutableMap() ?: mutableMapOf()
            // Удаляем ключи от предыдущего запуска плагина
            current.keys.removeAll(task.injectedKeys)
            task.injectedKeys.clear()

            // Добавляем актуальные из .env, не затирая заданные вручную в UI
            for ((k, v) in newVars) {
                if (!current.containsKey(k)) {
                    current[k] = v
                    task.injectedKeys.add(k)
                }
            }
            setEnvs.invoke(target, current)
            return
        }

        // Вариант 2: EnvironmentVariablesData
        val dataGetter = clazz.methods.firstOrNull {
            (it.name == "getEnvsData" || it.name == "getEnvironmentVariables") && it.parameterCount == 0
        }
        val dataSetter = clazz.methods.firstOrNull {
            (it.name == "setEnvsData" || it.name == "setEnvironmentVariables") && it.parameterCount == 1
        }
        if (dataGetter != null && dataSetter != null) {
            val envData = dataGetter.invoke(target) ?: return
            val getEnvsFromData = envData.javaClass.methods.firstOrNull { it.name == "getEnvs" && it.parameterCount == 0 }
            val withMethod = envData.javaClass.methods.firstOrNull { it.name == "with" && it.parameterCount == 1 }

            if (getEnvsFromData != null && withMethod != null) {
                val current = (getEnvsFromData.invoke(envData) as? Map<String, String>)?.toMutableMap() ?: mutableMapOf()
                current.keys.removeAll(task.injectedKeys)
                task.injectedKeys.clear()

                for ((k, v) in newVars) {
                    if (!current.containsKey(k)) {
                        current[k] = v
                        task.injectedKeys.add(k)
                    }
                }
                val updatedData = withMethod.invoke(envData, current)
                dataSetter.invoke(target, updatedData)
            }
        }
    }

    private fun parseDotEnv(file: File): Map<String, String> {
        val result = mutableMapOf<String, String>()
        file.forEachLine { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachLine

            val cleanLine = if (line.startsWith("export ")) line.removePrefix("export ").trim() else line
            val idx = cleanLine.indexOf('=')
            if (idx <= 0) return@forEachLine

            val key = cleanLine.substring(0, idx).trim()
            var value = cleanLine.substring(idx + 1).trim()

            if ((value.startsWith("\"") && value.endsWith("\"")) ||
                (value.startsWith("'") && value.endsWith("'"))
            ) {
                value = value.substring(1, value.length - 1)
            }
            result[key] = value
        }
        return result
    }
}
