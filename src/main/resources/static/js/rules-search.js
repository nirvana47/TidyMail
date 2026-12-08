(() => {
    const form = document.getElementById('rulesSenderSearch');
    const input = document.getElementById('rulesSender');
    const status = document.getElementById('rulesSenderStatus');
    const deleteAllDrafts = document.getElementById('deleteAllDrafts');
    const savedTable = document.getElementById('savedRulesTable');
    const rows = Array.from(document.querySelectorAll('[data-rule-senders]'), row => ({
        row,
        entries: row.dataset.ruleSenders.split(' ').filter(Boolean)
    }));

    function applySearch(query) {
        let matches = 0;
        let hasSavedMatch = false;
        for (const {row, entries} of rows) {
            const visible = !query || entries.some(entry => entry.includes(query));
            row.hidden = !visible;
            if (visible) {
                matches++;
                if (savedTable.contains(row)) hasSavedMatch = true;
            }
        }
        savedTable.hidden = Boolean(query) && !hasSavedMatch;
        deleteAllDrafts.hidden = Boolean(query);
        status.textContent = !query ? '' : matches === 0 ? 'No rules match this sender' :
            matches === 1 ? '1 matching rule' : matches + ' matching rules';
    }

    function clearSearch() {
        input.value = '';
        applySearch('');
    }

    form.addEventListener('submit', event => {
        event.preventDefault();
        applySearch(input.value.trim().toLowerCase());
    });
    input.addEventListener('input', () => {
        if (!input.value.trim()) clearSearch();
    });
    document.getElementById('rulesSenderClear').addEventListener('click', () => {
        clearSearch();
        input.focus();
    });
    clearSearch();
    form.hidden = false;
})();
