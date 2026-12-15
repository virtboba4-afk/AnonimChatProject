// Автозапуск пайплайна при каждом старте Jenkins.
// Скрипты из init.groovy.d Jenkins выполняет при загрузке. Сборку ставим в очередь
// только после полного старта: если поставить её раньше, Jenkins при загрузке очереди её выбросит.
import hudson.init.InitMilestone
import hudson.model.Cause
import hudson.model.CauseAction
import jenkins.model.Jenkins

Thread.start('startup-build') {
    def jenkins = Jenkins.get()
    while (jenkins.initLevel != InitMilestone.COMPLETED) {
        sleep(1000)
    }
    sleep(5000)
    def job = jenkins.getItemByFullName('anonimchat')
    if (job != null) {
        job.scheduleBuild2(0, new CauseAction(new Cause.RemoteCause('jenkins', 'Автозапуск при старте Jenkins')))
        println 'startup-build: сборка anonimchat поставлена в очередь'
    } else {
        println 'startup-build: задача anonimchat не найдена'
    }
}
