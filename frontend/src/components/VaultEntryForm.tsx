import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { VaultEntry } from '../types/vault';
// WIKI4AI-87: SVG icons (no emoji — the container has no emoji font)
import { EyeIcon, EyeOffIcon } from './icons';
// WIKI4AI-242 (FE): UX hint only — the security gate is the 234 guard on the server.
import { findNotesSecrets } from '../utils/vaultNotesSecrets';
import './VaultEntryForm.css';

export interface VaultEntryFormData {
  title: string;
  url: string;
  groupPath: string;
  username: string;
  password: string;
  notes: string;
}

export interface VaultEntryFormProps {
  entry?: VaultEntry | null;
  existingGroups?: string[];
  onSubmit: (data: VaultEntryFormData) => Promise<void>;
  onCancel: () => void;
  isSubmitting?: boolean;
  error?: string | null;
}

const DEFAULT_FORM_DATA: VaultEntryFormData = {
  title: '',
  url: '',
  groupPath: '',
  username: '',
  password: '',
  notes: '',
};

function generatePassword(length = 16): string {
  const charset = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@#$%^&*';
  let result = '';
  for (let i = 0; i < length; i++) {
    result += charset.charAt(Math.floor(Math.random() * charset.length));
  }
  return result;
}

const VaultEntryForm: React.FC<VaultEntryFormProps> = ({
  entry,
  existingGroups = [],
  onSubmit,
  onCancel,
  isSubmitting = false,
  error,
}) => {
  const { t } = useTranslation();
  const [formData, setFormData] = useState<VaultEntryFormData>(DEFAULT_FORM_DATA);
  const [showPassword, setShowPassword] = useState(false);
  const [fieldErrors, setFieldErrors] = useState<Partial<Record<keyof VaultEntryFormData, string>>>({});
  const [showGroupSuggestions, setShowGroupSuggestions] = useState(false);
  // WIKI4AI-242: the split suggestion is an expandable panel, opened by a real
  // button (keyboard-operable, announced). It is guidance — it never blocks the
  // save and never moves a value into url/groupPath, the two plaintext columns.
  const [splitHintOpen, setSplitHintOpen] = useState(false);

  // WIKI4AI-179: closing the group-suggestion dropdown on blur is delayed 150 ms
  // so a click on a suggestion still lands. That timer is tracked and cancelled
  // on unmount — an untracked one called `setShowGroupSuggestions(false)` after
  // the form was already gone.
  const blurTimerRef = useRef<number | null>(null);

  const scheduleGroupSuggestionClose = useCallback(() => {
    // Re-arming the blur slot cancels the previous pending close, so a stale
    // timer can never undo a focus that happened after an earlier blur.
    if (blurTimerRef.current !== null) {
      window.clearTimeout(blurTimerRef.current);
    }
    blurTimerRef.current = window.setTimeout(() => {
      blurTimerRef.current = null;
      setShowGroupSuggestions(false);
    }, 150);
  }, []);

  useEffect(() => {
    return () => {
      if (blurTimerRef.current !== null) {
        window.clearTimeout(blurTimerRef.current);
        blurTimerRef.current = null;
      }
    };
  }, []);

  useEffect(() => {
    if (entry) {
      setFormData({
        title: entry.title || '',
        url: entry.url || '',
        groupPath: entry.groupPath || '',
        username: entry.data.username || '',
        password: entry.data.password || '',
        notes: entry.data.notes || '',
      });
    } else {
      setFormData(DEFAULT_FORM_DATA);
    }
    setSplitHintOpen(false);
  }, [entry]);

  // WIKI4AI-242: findings are (kind, position) — the notes value itself never
  // enters the rendered warning. Recomputed live so the hint disappears as soon
  // as the user strips the secret-shaped line.
  const notesFindings = useMemo(() => findNotesSecrets(formData.notes), [formData.notes]);

  const validate = (): boolean => {
    const errors: Partial<Record<keyof VaultEntryFormData, string>> = {};

    if (!formData.title.trim()) {
      errors.title = t('vault.errTitleRequired');
    }

    if (!formData.password) {
      errors.password = t('vault.errPasswordRequired');
    }

    if (formData.url && !isValidUrl(formData.url)) {
      errors.url = t('vault.errValidUrl');
    }

    setFieldErrors(errors);
    return Object.keys(errors).length === 0;
  };

  const isValidUrl = (value: string): boolean => {
    try {
      new URL(value);
      return true;
    } catch {
      return false;
    }
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!validate()) return;
    await onSubmit(formData);
  };

  const handleChange = (field: keyof VaultEntryFormData, value: string) => {
    setFormData((prev) => ({ ...prev, [field]: value }));
    if (fieldErrors[field]) {
      setFieldErrors((prev) => {
        const next = { ...prev };
        delete next[field];
        return next;
      });
    }
  };

  const handleGeneratePassword = () => {
    const newPassword = generatePassword();
    handleChange('password', newPassword);
    setShowPassword(true);
  };

  const filteredGroups = existingGroups.filter((g) =>
    g.toLowerCase().includes(formData.groupPath.toLowerCase()),
  );

  const isEditMode = !!entry;

  return (
    <form onSubmit={handleSubmit} className="vault-entry-form">
      <h3>{isEditMode ? t('vault.editEntry') : t('vault.addNewEntry')}</h3>

      <div className="form-field">
        <label htmlFor="vault-form-title">{t('vault.titleField')}</label>
        <input
          id="vault-form-title"
          type="text"
          placeholder={t('vault.titlePlaceholder')}
          value={formData.title}
          onChange={(e) => handleChange('title', e.target.value)}
          autoFocus
          data-testid="vault-form-title-input"
        />
        {fieldErrors.title && <span className="field-error">{fieldErrors.title}</span>}
      </div>

      <div className="form-field">
        <label htmlFor="vault-form-url">{t('markdown.urlLabel')}</label>
        <input
          id="vault-form-url"
          type="text"
          placeholder={t('vault.urlPlaceholder')}
          value={formData.url}
          onChange={(e) => handleChange('url', e.target.value)}
          data-testid="vault-form-url-input"
        />
        {fieldErrors.url && <span className="field-error">{fieldErrors.url}</span>}
      </div>

      <div className="form-field">
        <label htmlFor="vault-form-group-path">{t('vault.groupPathLabel')}</label>
        <div className="group-path-wrapper">
          <input
            id="vault-form-group-path"
            type="text"
            placeholder={t('vault.groupPathPlaceholder')}
            value={formData.groupPath}
            onChange={(e) => handleChange('groupPath', e.target.value)}
            onFocus={() => setShowGroupSuggestions(true)}
            onBlur={scheduleGroupSuggestionClose}
            data-testid="vault-form-group-path-input"
          />
          {showGroupSuggestions && filteredGroups.length > 0 && (
            <ul className="group-suggestions">
              {filteredGroups.map((g) => (
                <li
                  key={g}
                  onClick={() => {
                    handleChange('groupPath', g);
                    setShowGroupSuggestions(false);
                  }}
                  data-testid={`vault-form-group-suggestion-${g.replace(/\//g, '-')}`}
                >
                  {g || '/'}
                </li>
              ))}
            </ul>
          )}
        </div>
      </div>

      <div className="form-field">
        <label htmlFor="vault-form-username">{t('admin.username')}</label>
        <input
          id="vault-form-username"
          type="text"
          placeholder={t('vault.usernamePlaceholder')}
          value={formData.username}
          onChange={(e) => handleChange('username', e.target.value)}
          data-testid="vault-form-username-input"
        />
      </div>

      <div className="form-field">
        <label htmlFor="vault-form-password">{t('admin.password')}</label>
        <div className="password-wrapper">
          <input
            id="vault-form-password"
            type={showPassword ? 'text' : 'password'}
            placeholder={t('vault.passwordPlaceholder')}
            value={formData.password}
            onChange={(e) => handleChange('password', e.target.value)}
            data-testid="vault-form-password-input"
          />
          <button
            type="button"
            className="toggle-password-btn"
            onClick={() => setShowPassword((prev) => !prev)}
            aria-label={showPassword ? t('vault.hidePassword') : t('vault.showPassword')}
            data-testid="vault-form-toggle-password-button"
          >
            {showPassword ? <EyeOffIcon size={18} /> : <EyeIcon size={18} />}
          </button>
        </div>
        <div className="password-actions">
          <button
            type="button"
            className="generate-password-btn"
            onClick={handleGeneratePassword}
            data-testid="vault-form-generate-password-button"
          >
            {t('vault.generatePassword')}
          </button>
        </div>
        {fieldErrors.password && <span className="field-error">{fieldErrors.password}</span>}
      </div>

      <div className="form-field">
        <label htmlFor="vault-form-notes">{t('vault.notesLabel')}</label>
        <textarea
          id="vault-form-notes"
          placeholder={t('vault.notesPlaceholder')}
          value={formData.notes}
          onChange={(e) => handleChange('notes', e.target.value)}
          rows={3}
          data-testid="vault-form-notes-input"
        />
        {notesFindings.length > 0 && (
          <div
            className="notes-secret-warning"
            role="status"
            aria-live="polite"
            data-testid="vault-notes-secret-warning"
          >
            <p className="notes-secret-warning-title">{t('vault.notesSecretWarningTitle')}</p>
            <ul className="notes-secret-findings">
              {notesFindings.map((f) => (
                <li key={f.kind}>
                  {t('vault.notesSecretFinding', {
                    kind: t(`vault.secretKind.${f.kind}`),
                    position: f.position,
                  })}
                </li>
              ))}
            </ul>
            <button
              type="button"
              className="notes-secret-split-btn"
              onClick={() => setSplitHintOpen((open) => !open)}
              aria-expanded={splitHintOpen}
              aria-controls="vault-notes-split-panel"
              data-testid="vault-notes-secret-split-button"
            >
              {t('vault.notesSecretSplitButton')}
            </button>
            {splitHintOpen && (
              <div className="notes-secret-split-panel" id="vault-notes-split-panel" data-testid="vault-notes-secret-split-panel">
                <p>{t('vault.notesSecretSplitIntro')}</p>
                <ol>
                  <li>{t('vault.notesSecretSplitHow1')}</li>
                  <li>{t('vault.notesSecretSplitHow2')}</li>
                  <li>{t('vault.notesSecretSplitHow3')}</li>
                </ol>
                <p className="notes-secret-split-never-title">{t('vault.notesSecretSplitNeverTitle')}</p>
                <ul className="notes-secret-split-never">
                  <li>{t('vault.notesSecretSplitNever1')}</li>
                  <li>{t('vault.notesSecretSplitNever2')}</li>
                </ul>
              </div>
            )}
          </div>
        )}
      </div>

      {error && <p className="form-error">{error}</p>}

      <div className="form-actions">
        <button type="submit" className="btn-primary" disabled={isSubmitting}>
          {isEditMode ? t('project.saveChanges') : t('vault.addEntry')}
        </button>
        <button type="button" onClick={onCancel} className="btn-secondary">
          {t('common.cancel')}
        </button>
      </div>
    </form>
  );
};

export default VaultEntryForm;
