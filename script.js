const form = document.getElementById("decisionForm");
const button = document.getElementById("ask");
const questionBox = document.getElementById("question");
const contextBox = document.getElementById("context");
const typeBox = document.getElementById("type");
const optionsSection = document.getElementById("optionsSection");
const optionsLabel = document.getElementById("optionsLabel");
const optionsHint = document.getElementById("optionsHint");
const optionsBox = document.getElementById("options");

const resultBox = document.getElementById("result");
const resultTitle = document.getElementById("resultTitle");
const answerBox = document.getElementById("answer");
const detailsBox = document.getElementById("resultDetails");

function showResult(title, answer, details = "", isError = false) {
    resultBox.hidden = false;
    resultBox.classList.toggle("error", isError);
    resultTitle.textContent = title;
    answerBox.textContent = answer;
    detailsBox.textContent = details;
}

function updateOptionsVisibility() {
    const type = typeBox.value;

    optionsSection.hidden = type === "yesno";
    optionsBox.required = type !== "yesno";

    if (type === "score") {
        optionsLabel.textContent =
            "Score levels — lowest to highest";

        optionsHint.textContent =
            "Enter 2–10 levels, one per line. The first level is 0.";

        optionsBox.placeholder =
            "Routine: can wait\nImportant: needs attention today\nCritical: immediate attention";
    } else {
        optionsLabel.textContent = "Options — one per line";

        optionsHint.textContent =
            "Enter 2–26 different options.";

        optionsBox.placeholder =
            "Practice problems alone\nStudy with friends\nWatch review videos";
    }
}

function isValidNumber(value, minimum, maximum) {
    return (
        typeof value === "number" &&
        Number.isFinite(value) &&
        value >= minimum &&
        value <= maximum
    );
}

typeBox.addEventListener("change", updateOptionsVisibility);
updateOptionsVisibility();

form.addEventListener("submit", async event => {
    event.preventDefault();

    if (button.disabled) {
        return;
    }

    const question = questionBox.value.trim();
    const context = contextBox.value.trim();
    const type = typeBox.value;

    if (question === "") {
        showResult("Check your input", "Enter a question.", "", true);
        questionBox.focus();
        return;
    }

    const decision = {
        type: "noul",
        instructions: question
    };

    const optionLabels = {};
    let levels = [];

    if (type === "choice" || type === "score") {
        levels = optionsBox.value
            .split("\n")
            .map(value => value.trim())
            .filter(value => value !== "");

        const maximum = type === "score" ? 10 : 26;

        if (levels.length < 2 || levels.length > maximum) {
            showResult(
                "Check your input",
                "Enter between 2 and " + maximum + " options or levels.",
                "",
                true
            );
            optionsBox.focus();
            return;
        }

        const uniqueValues = new Set(
            levels.map(value => value.toLowerCase())
        );

        if (uniqueValues.size !== levels.length) {
            showResult(
                "Check your input",
                "Use different descriptions for each option or level.",
                "",
                true
            );
            return;
        }

        decision.type = type;

        if (type === "choice") {
            const criteria = {};

            levels.forEach((description, index) => {
                const label = "option_" + (index + 1);

                criteria[label] = description;
                optionLabels[label] = description;
            });

            decision.criteria = criteria;
        } else {
            decision.criteria = levels;
        }
    }

    const requestBody = {
        model: "clef-flash:9b",
        state: context || "No additional context provided.",
        questions: {
            decision: decision
        }
    };

    const controls = Array.from(form.elements);
    const disabledStates = controls.map(control => control.disabled);

    controls.forEach(control => {
        control.disabled = true;
    });

    resultBox.setAttribute("aria-busy", "true");
    button.textContent = "Asking Clef...";

    showResult(
        "Working",
        "Evaluating your question...",
        "The first request may take longer while the model loads."
    );

    try {
        const response = await fetch("/api/ask", {
            method: "POST",
            headers: {
                "Content-Type": "application/json"
            },
            body: JSON.stringify(requestBody)
        });

        const responseText = await response.text();

        if (!response.ok) {
            let message = responseText;

            try {
                const errorData = JSON.parse(responseText);

                if (typeof errorData.error === "string") {
                    message = errorData.error;
                } else if (typeof errorData.error?.message === "string") {
                    message = errorData.error.message;
                }
            } catch {
                message = responseText;
            }

            throw new Error(
                message || "Server returned " + response.status
            );
        }

        const data = JSON.parse(responseText);
        const result = data.answers?.decision;

        if (type === "choice") {
            const selectedOption = optionLabels[result?.choice];

            if (selectedOption === undefined) {
                throw new Error("The model returned an unexpected choice.");
            }

            const probability = result.probabilities?.[result.choice];

            const details = isValidNumber(probability, 0, 1)
                ? "Estimated probability for this option: " +
                    (probability * 100).toFixed(1) + "%"
                : "";

            showResult("Answer", selectedOption, details);
        } else if (type === "score") {
            const maximumScore = levels.length - 1;
            const score = result?.score;

            if (!isValidNumber(score, 0, maximumScore)) {
                throw new Error("The model returned an unexpected score.");
            }

            const scale = levels
                .map((level, index) => index + " = " + level)
                .join("\n");

            showResult(
                "Score",
                score.toFixed(2) + " out of " + maximumScore,
                scale
            );
        } else {
            const probability = result?.noul;

            if (!isValidNumber(probability, 0, 1)) {
                throw new Error("The model returned an unexpected answer.");
            }

            showResult(
                "Answer",
                probability >= 0.5 ? "Yes" : "No",
                "Estimated Yes probability: " +
                    (probability * 100).toFixed(1) + "%"
            );
        }
    } catch (error) {
        showResult(
            "Request failed",
            error.message,
            "Check that Ollama and the Java server are running.",
            true
        );
    } finally {
        controls.forEach((control, index) => {
            control.disabled = disabledStates[index];
        });

        button.textContent = "Ask Clef";
        resultBox.setAttribute("aria-busy", "false");
    }
});