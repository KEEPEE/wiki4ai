/**
 * WIKI4AI-242 (FE follow-up): the vault entry form warns when `notes` look
 * like they carry secrets, and offers the split into separate entries.
 *
 * Held to:
 *   * the warning appears on secret-shaped notes and disappears on plain text,
 *   * the rendered warning NEVER contains the secret value (asserted against
 *     the artificial string below),
 *   * the split suggestion is a real button; opening it changes nothing in
 *     url / groupPath — the two plaintext columns must not receive a value,
 *   * saving behaves exactly as before (regression),
 *   * accessibility: announced live region + keyboard-operable button.
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import VaultEntryForm from '../components/VaultEntryForm';

const DEMO_VALUE = 'glpat-DEMO-HODNOTA-NIE-TAJOMSTVO';
const DEMO_NOTES = `login token ${DEMO_VALUE} pre CI`;

const mockOnSubmit = vi.fn();
const mockOnCancel = vi.fn();

function renderForm() {
  return render(<VaultEntryForm onSubmit={mockOnSubmit} onCancel={mockOnCancel} />);
}

async function typeInto(notes: string) {
  const user = userEvent.setup();
  await user.type(screen.getByTestId('vault-form-notes-input'), notes);
  return user;
}

describe('VaultEntryForm — notes secret warning (WIKI4AI-242)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockOnSubmit.mockResolvedValue(undefined);
  });

  it('warns when notes look like they carry a secret', async () => {
    renderForm();
    await typeInto(DEMO_NOTES);
    const warning = screen.getByTestId('vault-notes-secret-warning');
    expect(warning).toBeInTheDocument();
    // kind label + position, in the default test locale (en)
    expect(warning).toHaveTextContent('GitLab token');
    expect(warning).toHaveTextContent('character 12');
  });

  it('warning disappears when notes are ordinary text', async () => {
    renderForm();
    const user = await typeInto(DEMO_NOTES);
    expect(screen.getByTestId('vault-notes-secret-warning')).toBeInTheDocument();
    await user.clear(screen.getByTestId('vault-form-notes-input'));
    await user.type(screen.getByTestId('vault-form-notes-input'), 'Account for the staging box.');
    expect(screen.queryByTestId('vault-notes-secret-warning')).not.toBeInTheDocument();
  });

  it('the rendered warning never shows the secret value', async () => {
    renderForm();
    await typeInto(DEMO_NOTES);
    const warning = screen.getByTestId('vault-notes-secret-warning');
    expect(warning.textContent).not.toContain(DEMO_VALUE);
    // the notes textarea legitimately holds what the user typed; everything
    // outside it — the warning, the panel, the rest of the form — must not
    const notesField = screen.getByTestId<HTMLTextAreaElement>('vault-form-notes-input');
    const bodyWithoutNotes = document.body.textContent!.replace(notesField.value, '');
    expect(bodyWithoutNotes).not.toContain(DEMO_VALUE);
  });

  it('split suggestion is a real button and never moves a value into url or groupPath', async () => {
    renderForm();
    const user = userEvent.setup();
    await user.type(screen.getByTestId('vault-form-url-input'), 'https://git.example.com');
    await user.type(screen.getByTestId('vault-form-group-path-input'), '/Work');
    await user.type(screen.getByTestId('vault-form-notes-input'), DEMO_NOTES);

    const button = screen.getByTestId('vault-notes-secret-split-button');
    expect(button).toHaveAttribute('type', 'button');
    expect(button).toHaveAttribute('aria-expanded', 'false');

    await user.click(button);
    const panel = screen.getByTestId('vault-notes-secret-split-panel');
    expect(panel).toBeInTheDocument();
    // the never-rules are stated to the user
    expect(panel).toHaveTextContent(/URL/i);
    expect(panel).toHaveTextContent(/group path/i);

    // the suggestion is guidance only: the plaintext fields keep exactly what
    // the user typed — no value was routed into them
    expect(screen.getByTestId('vault-form-url-input')).toHaveValue('https://git.example.com');
    expect(screen.getByTestId('vault-form-group-path-input')).toHaveValue('/Work');
    // and the panel itself repeats no value
    expect(panel.textContent).not.toContain(DEMO_VALUE);
  });

  it('saving with the warning present behaves exactly as before (regression)', async () => {
    renderForm();
    const user = userEvent.setup();
    await user.type(screen.getByTestId('vault-form-title-input'), 'GitLab CI');
    await user.type(screen.getByTestId('vault-form-password-input'), 'FakeHeslo123');
    await user.type(screen.getByTestId('vault-form-notes-input'), DEMO_NOTES);
    // the warning is a hint, not a gate — submit is not disabled and succeeds
    await user.click(screen.getByText('Add Entry'));
    expect(mockOnSubmit).toHaveBeenCalledTimes(1);
    expect(mockOnSubmit).toHaveBeenCalledWith({
      title: 'GitLab CI',
      url: '',
      groupPath: '',
      username: '',
      password: 'FakeHeslo123',
      notes: DEMO_NOTES,
    });
  });

  it('the warning is announced (role=status live region)', async () => {
    renderForm();
    await typeInto(DEMO_NOTES);
    const warning = screen.getByTestId('vault-notes-secret-warning');
    expect(warning).toHaveAttribute('role', 'status');
    expect(warning).toHaveAttribute('aria-live', 'polite');
  });

  it('the split button is keyboard-operable', async () => {
    renderForm();
    const user = userEvent.setup();
    await user.type(screen.getByTestId('vault-form-notes-input'), DEMO_NOTES);

    // Tab from the notes field reaches the split button, Enter opens the panel
    await user.tab();
    expect(screen.getByTestId('vault-notes-secret-split-button')).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(screen.getByTestId('vault-notes-secret-split-panel')).toBeInTheDocument();
    expect(screen.getByTestId('vault-notes-secret-split-button')).toHaveAttribute('aria-expanded', 'true');
    await user.keyboard('{Enter}');
    expect(screen.queryByTestId('vault-notes-secret-split-panel')).not.toBeInTheDocument();
  });
});
