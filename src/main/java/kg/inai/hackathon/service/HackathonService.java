package kg.inai.hackathon.service;

import kg.inai.hackathon.entity.Criterion;
import kg.inai.hackathon.entity.Hackathon;
import kg.inai.hackathon.entity.User;
import kg.inai.hackathon.entity.enums.HackathonStatus;
import kg.inai.hackathon.entity.enums.JuryMode;
import kg.inai.hackathon.repository.CriterionRepository;
import kg.inai.hackathon.repository.HackathonRepository;
import kg.inai.hackathon.repository.TeamRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
public class HackathonService {

    private final HackathonRepository hackathonRepository;
    private final CriterionRepository criterionRepository;
    private final TeamRepository teamRepository;
    private final AuditService auditService;

    public HackathonService(HackathonRepository hackathonRepository,
                            CriterionRepository criterionRepository,
                            TeamRepository teamRepository,
                            AuditService auditService) {
        this.hackathonRepository = hackathonRepository;
        this.criterionRepository = criterionRepository;
        this.teamRepository = teamRepository;
        this.auditService = auditService;
    }

    public List<Hackathon> getPublicActiveHackathons() {
        return hackathonRepository.findByStatusInOrderByRegStartAsc(List.of(
                HackathonStatus.PUBLISHED,
                HackathonStatus.RUNNING,
                HackathonStatus.MENTORING,
                HackathonStatus.JUDGING
        ));
    }

    public List<Hackathon> getAllForAdmin() {
        return hackathonRepository.findAllByOrderByRegStartDesc();
    }

    public Hackathon getById(Long id) {
        return hackathonRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Хакатон не найден"));
    }

    public List<Criterion> defaultCriteria(Hackathon hackathon) {
        return List.of(
                buildCriterion(hackathon, "Актуальность и польза", "Насколько задача важна и применима на практике", (short) 20, (short) 10, (short) 1),
                buildCriterion(hackathon, "Техническая реализация", "Качество архитектуры, кода и работоспособность прототипа", (short) 30, (short) 10, (short) 2),
                buildCriterion(hackathon, "Новизна решения", "Оригинальность подхода и технологическая новизна", (short) 20, (short) 10, (short) 3),
                buildCriterion(hackathon, "Качество презентации", "Ясность подачи, структура и убедительность выступления", (short) 15, (short) 10, (short) 4),
                buildCriterion(hackathon, "Готовность к запуску", "Потенциал внедрения и масштабирования", (short) 15, (short) 10, (short) 5)
        );
    }

    private Criterion buildCriterion(Hackathon h, String name, String desc, short weight, short maxScore, short order) {
        Criterion c = new Criterion();
        c.setHackathon(h);
        c.setName(name);
        c.setDescription(desc);
        c.setWeight(weight);
        c.setMaxScore(maxScore);
        c.setSortOrder(order);
        return c;
    }

    @Transactional
    public Hackathon saveHackathon(User admin, Hackathon form, List<String> critNames, List<String> critDescs,
                                   List<Short> critWeights, List<Short> critMaxScores, boolean publishNow) {
        validateTimeline(form);

        boolean isNew = (form.getId() == null);
        Hackathon target;
        if (isNew) {
            target = new Hackathon();
            target.setStatus(HackathonStatus.DRAFT);
        } else {
            target = getById(form.getId());
        }

        String oldStatus = target.getStatus().name();
        target.setTitle(form.getTitle().trim());
        target.setShortDescription(form.getShortDescription().trim());
        target.setTaskText(form.getTaskText());
        target.setBannerUrl(form.getBannerUrl());
        target.setRegStart(form.getRegStart());
        target.setRegDeadline(form.getRegDeadline());
        target.setSubmitDeadline(form.getSubmitDeadline());
        target.setMentorDeadline(form.getMentorDeadline());
        target.setJuryStart(form.getJuryStart());
        target.setJuryDeadline(form.getJuryDeadline());
        target.setResultsDate(form.getResultsDate());
        target.setMinTeamSize(form.getMinTeamSize() != null ? form.getMinTeamSize() : 1);
        target.setMaxTeamSize(form.getMaxTeamSize() != null ? form.getMaxTeamSize() : 5);
        target.setMentorsPerTeam(form.getMentorsPerTeam() != null ? form.getMentorsPerTeam() : 1);
        target.setAutoStages(form.isAutoStages());
        target.setJuryMode(form.getJuryMode() != null ? form.getJuryMode() : JuryMode.ALL_EVALUATE_ALL);
        target.setShowMentorCommentToJury(form.isShowMentorCommentToJury());
        target.setRequireAllMentors(form.isRequireAllMentors());
        if (form.getChecklistItems() != null && !form.getChecklistItems().isBlank()) {
            target.setChecklistItems(form.getChecklistItems());
        }

        target = hackathonRepository.save(target);

        // Update criteria if judging hasn't started (TZ 7.3 rule 2)
        boolean judgingStarted = target.getStatus() == HackathonStatus.JUDGING
                || target.getStatus() == HackathonStatus.FINISHED
                || target.getStatus() == HackathonStatus.ARCHIVED;

        if (!judgingStarted && critNames != null && !critNames.isEmpty()) {
            target.getCriteria().clear();
            criterionRepository.deleteByHackathonId(target.getId());
            short order = 1;
            for (int i = 0; i < critNames.size(); i++) {
                String cName = critNames.get(i);
                if (cName == null || cName.isBlank()) continue;
                Short weight = (critWeights != null && i < critWeights.size() && critWeights.get(i) != null) ? critWeights.get(i) : 0;
                Short max = (critMaxScores != null && i < critMaxScores.size() && critMaxScores.get(i) != null) ? critMaxScores.get(i) : 10;
                String desc = (critDescs != null && i < critDescs.size()) ? critDescs.get(i) : "";
                Criterion c = buildCriterion(target, cName.trim(), desc, weight, max, order++);
                target.getCriteria().add(c);
            }
            target = hackathonRepository.save(target);
        }

        if (publishNow) {
            int weightSum = target.getCriteria().stream().mapToInt(Criterion::getWeight).sum();
            if (weightSum != 100) {
                throw new IllegalStateException("Сумма весов всех критериев должна равняться 100% (сейчас: " + weightSum + "%)");
            }
            if (target.getStatus() == HackathonStatus.DRAFT) {
                target.setStatus(HackathonStatus.PUBLISHED);
                target = hackathonRepository.save(target);
            }
        }

        auditService.log(admin, isNew ? "HACKATHON_CREATE" : "HACKATHON_UPDATE", "hackathon", target.getId(),
                isNew ? null : oldStatus, target.getTitle() + " [" + target.getStatus() + "]");
        return target;
    }

    @Transactional
    public void publish(User admin, Long id) {
        Hackathon h = getById(id);
        int weightSum = criterionRepository.findByHackathonIdOrderBySortOrderAsc(id).stream()
                .mapToInt(Criterion::getWeight).sum();
        if (weightSum != 100) {
            throw new IllegalStateException("Нельзя опубликовать хакатон: сумма весов критериев должна быть 100% (сейчас " + weightSum + "%)");
        }
        String old = h.getStatus().name();
        h.setStatus(HackathonStatus.PUBLISHED);
        hackathonRepository.save(h);
        auditService.log(admin, "HACKATHON_PUBLISH", "hackathon", id, old, HackathonStatus.PUBLISHED.name());
    }

    @Transactional
    public void changeStage(User admin, Long id, HackathonStatus newStatus) {
        Hackathon h = getById(id);
        if (newStatus == HackathonStatus.PUBLISHED) {
            int weightSum = criterionRepository.findByHackathonIdOrderBySortOrderAsc(id).stream()
                    .mapToInt(Criterion::getWeight).sum();
            if (weightSum != 100) {
                throw new IllegalStateException("Сумма весов критериев должна быть 100%");
            }
        }
        String old = h.getStatus().name();
        h.setStatus(newStatus);
        hackathonRepository.save(h);
        auditService.log(admin, "HACKATHON_STAGE", "hackathon", id, old, newStatus.name());
    }

    @Transactional
    public void archive(User admin, Long id, String confirmTitle) {
        Hackathon h = getById(id);
        if (!h.getTitle().equals(confirmTitle)) {
            throw new IllegalArgumentException("Название хакатона для подтверждения введено неверно");
        }
        String old = h.getStatus().name();
        h.setStatus(HackathonStatus.ARCHIVED);
        hackathonRepository.save(h);
        auditService.log(admin, "HACKATHON_ARCHIVE", "hackathon", id, old, HackathonStatus.ARCHIVED.name());
    }

    @Transactional
    public void delete(User admin, Long id, String confirmTitle) {
        Hackathon h = getById(id);
        if (!h.getTitle().equals(confirmTitle)) {
            throw new IllegalArgumentException("Название хакатона для подтверждения введено неверно");
        }
        long teamsCount = teamRepository.countByHackathonId(id);
        if (teamsCount > 0) {
            throw new IllegalStateException("Удаление невозможно: в хакатоне уже есть команды (" + teamsCount + "). Используйте архивирование.");
        }
        String title = h.getTitle();
        hackathonRepository.delete(h);
        auditService.log(admin, "HACKATHON_DELETE", "hackathon", id, title, null);
    }

    private void validateTimeline(Hackathon h) {
        if (h.getRegStart() == null || h.getRegDeadline() == null || h.getSubmitDeadline() == null
                || h.getMentorDeadline() == null || h.getJuryStart() == null || h.getJuryDeadline() == null
                || h.getResultsDate() == null) {
            throw new IllegalArgumentException("Все даты этапов обязательны");
        }
        if (!(h.getRegStart().isBefore(h.getRegDeadline())
                && h.getRegDeadline().isBefore(h.getSubmitDeadline())
                && h.getSubmitDeadline().isBefore(h.getMentorDeadline())
                && h.getMentorDeadline().isBefore(h.getJuryStart())
                && h.getJuryStart().isBefore(h.getJuryDeadline())
                && !h.getJuryDeadline().isAfter(h.getResultsDate()))) {
            throw new IllegalArgumentException("Нарушен порядок дат: Начало рег. < Конец рег. < Подача работ < Отсев менторов < Начало жюри < Конец жюри <= Результаты");
        }
    }

    @Scheduled(fixedRate = 60000)
    @Transactional
    public void autoSwitchStages() {
        Instant now = Instant.now();
        List<Hackathon> active = hackathonRepository.findByStatusInOrderByRegStartAsc(List.of(
                HackathonStatus.PUBLISHED, HackathonStatus.RUNNING, HackathonStatus.MENTORING, HackathonStatus.JUDGING
        ));
        for (Hackathon h : active) {
            if (!h.isAutoStages()) continue;
            HackathonStatus next = h.getStatus();
            if (h.getStatus() == HackathonStatus.PUBLISHED && !now.isBefore(h.getRegStart())) {
                next = HackathonStatus.RUNNING;
            }
            if ((next == HackathonStatus.RUNNING || next == HackathonStatus.PUBLISHED) && now.isAfter(h.getSubmitDeadline())) {
                next = HackathonStatus.MENTORING;
            }
            if (next == HackathonStatus.MENTORING && !now.isBefore(h.getJuryStart())) {
                next = HackathonStatus.JUDGING;
            }
            if (next != h.getStatus()) {
                String old = h.getStatus().name();
                h.setStatus(next);
                hackathonRepository.save(h);
                auditService.log(null, "AUTO_STAGE_SWITCH", "hackathon", h.getId(), old, next.name());
            }
        }
    }
}
